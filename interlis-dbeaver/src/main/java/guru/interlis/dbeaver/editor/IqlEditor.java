package guru.interlis.dbeaver.editor;

import guru.interlis.dbeaver.datasource.InterlisDataSource;
import guru.interlis.dbeaver.result.IqlResult;
import guru.interlis.dbeaver.result.IqlResultGrid;
import guru.interlis.dbeaver.result.QuerySelection;
import guru.interlis.execution.OperationCancelledException;
import guru.interlis.explorer.Iql;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.ListenerList;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.IJobChangeEvent;
import org.eclipse.core.runtime.jobs.JobChangeAdapter;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.ITextViewer;
import org.eclipse.jface.text.ITextViewerExtension;
import org.eclipse.jface.text.contentassist.ContentAssistant;
import org.eclipse.jface.text.contentassist.ICompletionProposal;
import org.eclipse.jface.text.contentassist.IContentAssistProcessor;
import org.eclipse.jface.text.contentassist.IContextInformation;
import org.eclipse.jface.text.contentassist.IContextInformationValidator;
import org.eclipse.jface.text.presentation.PresentationReconciler;
import org.eclipse.jface.text.source.ISourceViewer;
import org.eclipse.jface.text.source.SourceViewerConfiguration;
import org.eclipse.jface.util.IPropertyChangeListener;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.SashForm;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Label;
import org.eclipse.ui.IEditorInput;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.editors.text.TextEditor;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.Log;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.model.DBPEventListener;
import org.jkiss.dbeaver.model.app.DBPDataSourceRegistry;
import org.jkiss.dbeaver.model.preferences.DBPPreferenceListener;
import org.jkiss.dbeaver.model.preferences.DBPPreferenceStore;
import org.jkiss.dbeaver.model.runtime.AbstractJob;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.runtime.DBWorkbench;
import org.jkiss.dbeaver.ui.editors.StringEditorInput;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static org.jkiss.dbeaver.ui.editors.sql.SQLPreferenceConstants.SQL_FORMAT_BOLD_KEYWORDS;

public final class IqlEditor extends TextEditor {
    private static final Log LOG = Log.getLog(IqlEditor.class);
    private static final int COMPLETION_DELAY_MS = 250;
    private final Assistant assistant = new Assistant();
    private final Runnable showPendingCompletion = this::showPendingCompletion;
    private final Set<DBPDataSourceRegistry> registries = new HashSet<>();
    private final ListenerList<Consumer<Optional<QuerySelection>>> selectionListeners = new ListenerList<>();
    private DBPEventListener connectionListener;
    private DBPPreferenceStore globalPreferences;
    private DBPPreferenceStore connectionPreferences;
    private DBPPreferenceListener keywordStyleListener;
    private Combo connections;
    private DBPDataSourceContainer connection;
    private InterlisDataSource displayedSession;
    private List<? extends DBPDataSourceContainer> choices = List.of();
    private long binding;
    private IqlProposal.Context offered;
    private IqlProposal.Context pendingCompletion;
    private Label queryStatus;
    private Button execute;
    private Button cancel;
    private IqlResultGrid results;
    private QueryJob query;
    private Optional<QuerySelection> resultSelection = Optional.empty();

    public IqlEditor() {
        assistant.setShowEmptyList(false);
        setSourceViewerConfiguration(new SourceViewerConfiguration() {
            @Override
            public ContentAssistant getContentAssistant(ISourceViewer viewer) {
                assistant.setContentAssistProcessor(new Processor(), IDocument.DEFAULT_CONTENT_TYPE);
                assistant.setInformationControlCreator(getInformationControlCreator(viewer));
                return assistant;
            }

            @Override
            public PresentationReconciler getPresentationReconciler(ISourceViewer viewer) {
                var presentation = new IqlPresentation(viewer.getTextWidget(), IqlEditor.this::boldKeywords);
                var reconciler = new PresentationReconciler();
                reconciler.setDamager(presentation, IDocument.DEFAULT_CONTENT_TYPE);
                reconciler.setRepairer(presentation, IDocument.DEFAULT_CONTENT_TYPE);
                return reconciler;
            }
        });
    }

    @Override
    public void createPartControl(Composite parent) {
        globalPreferences = DBWorkbench.getPlatform().getPreferenceStore();
        var panel = new Composite(parent, SWT.NONE);
        var layout = new GridLayout();
        layout.marginWidth = layout.marginHeight = 0;
        panel.setLayout(layout);
        var header = new Composite(panel, SWT.NONE);
        header.setLayout(new GridLayout(5, false));
        header.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        new Label(header, SWT.NONE).setText("INTERLIS connection:");
        connections = new Combo(header, SWT.DROP_DOWN | SWT.READ_ONLY);
        connections.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        connections.addListener(SWT.Selection, event -> {
            int index = connections.getSelectionIndex();
            selectConnection(index <= 0 ? null : choices.get(index - 1));
        });
        connections.addListener(SWT.FocusIn, event -> refreshConnections());
        execute = new Button(header, SWT.PUSH);
        execute.setText("Run IQL");
        execute.setToolTipText(SWT.MOD1 == SWT.COMMAND ? "Run IQL (⌘Enter)" : "Run IQL (Ctrl+Enter)");
        execute.addListener(SWT.Selection, event -> executeQuery());
        cancel = new Button(header, SWT.PUSH);
        cancel.setText("Cancel");
        cancel.setEnabled(false);
        cancel.addListener(SWT.Selection, event -> invalidateQuery("IQL query cancelled."));
        var suggest = new Button(header, SWT.PUSH);
        suggest.setText("Suggest");
        suggest.setToolTipText("Show IQL suggestions at the cursor (Ctrl+Space). Write FROM first to complete attributes.");
        suggest.addListener(SWT.Selection, event -> {
            getSourceViewer().getTextWidget().setFocus();
            showCompletion();
        });

        var sash = new SashForm(panel, SWT.VERTICAL);
        sash.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        var text = new Composite(sash, SWT.NONE);
        text.setLayout(new FillLayout());
        super.createPartControl(text);
        results = new IqlResultGrid(new Composite(sash, SWT.NONE), getSite(), this::publishResultSelection);
        sash.setWeights(55, 45);
        queryStatus = new Label(panel, SWT.NONE);
        queryStatus.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

        var viewer = getSourceViewer();
        var widget = viewer.getTextWidget();
        var display = widget.getDisplay();
        connectionListener = event -> display.asyncExec(() -> {
            if (!connections.isDisposed()) refreshConnections();
        });
        var themes = PlatformUI.getWorkbench().getThemeManager();
        Runnable refreshPresentation = () -> display.asyncExec(() -> {
            if (!widget.isDisposed()) viewer.invalidateTextPresentation();
        });
        IPropertyChangeListener themeListener = event -> refreshPresentation.run();
        keywordStyleListener = event -> {
            if (SQL_FORMAT_BOLD_KEYWORDS.equals(event.getProperty())) refreshPresentation.run();
        };
        themes.addPropertyChangeListener(themeListener);
        globalPreferences.addPropertyChangeListener(keywordStyleListener);
        widget.addDisposeListener(event -> {
            themes.removePropertyChangeListener(themeListener);
            globalPreferences.removePropertyChangeListener(keywordStyleListener);
            if (connectionPreferences != null) connectionPreferences.removePropertyChangeListener(keywordStyleListener);
        });
        refreshConnections();

        ((ITextViewerExtension) viewer).prependVerifyKeyListener(event -> {
            if (event.keyCode == SWT.ESC) cancelPendingCompletion();
            if ((event.keyCode == SWT.SPACE || event.character == ' ') && event.stateMask == SWT.CTRL) {
                event.doit = false;
                showCompletion();
            }
            if ((event.keyCode == SWT.CR || event.keyCode == SWT.KEYPAD_CR) && event.stateMask == SWT.MOD1) {
                event.doit = false;
                executeQuery();
            }
        });
        widget.addCaretListener(event -> {
            if (offered != null && !offered.equals(context())) hideProposals();
            if (pendingCompletion != null && !pendingCompletion.equals(context())) cancelPendingCompletion();
        });
        widget.addListener(SWT.FocusOut, event -> cancelPendingCompletion());
        viewer.addTextListener(event -> {
            var edit = event.getDocumentEvent();
            if (edit == null) return;
            invalidateQuery("");
            boolean hadProposals = offered != null;
            offered = null;
            if (hadProposals) display.asyncExec(() -> {
                // Let a proposal finish its own edit. Never close a newer popup.
                if (!widget.isDisposed() && offered == null) assistant.hide();
            });
            if (!widget.isFocusControl()) return;
            int inserted = edit.getText() == null ? 0 : edit.getText().length();
            pendingCompletion = new IqlProposal.Context(edit.getDocument(), edit.getOffset() + inserted,
                    activeSession(), binding);
            display.timerExec(COMPLETION_DELAY_MS, showPendingCompletion);
        });
    }

    private void showPendingCompletion() {
        var requested = pendingCompletion;
        cancelPendingCompletion();
        if (requested == null) return;
        var widget = getSourceViewer().getTextWidget();
        if (!widget.isDisposed() && widget.isFocusControl() && requested.equals(context())) {
            assistant.showPossibleCompletions();
        }
    }

    private void showCompletion() {
        cancelPendingCompletion();
        assistant.showPossibleCompletions();
    }

    private void cancelPendingCompletion() {
        pendingCompletion = null;
    }

    void selectConnection(DBPDataSourceContainer selected) {
        if (connection != selected) {
            connection = selected;
            binding++;
            dismiss();
        }
        refreshConnections();
    }

    private void refreshConnections() {
        var projects = DBWorkbench.getPlatform().getWorkspace().getProjects();
        for (var project : projects) {
            var registry = project.getDataSourceRegistry();
            if (registries.add(registry)) registry.addDataSourceListener(connectionListener);
        }
        choices = projects.stream().flatMap(project -> project.getDataSourceRegistry().getDataSources().stream())
                .filter(NewIqlScript::isInterlis).toList();
        int index = connection == null ? -1 : choices.indexOf(connection);
        if (index < 0 && connection != null) {
            connection = null;
            binding++;
            dismiss();
        }
        refreshKeywordPreferences();
        var session = activeSession();
        if (displayedSession != session) {
            dismiss();
            invalidateQuery("");
        }
        displayedSession = session;
        execute.setEnabled(session != null);
        connections.removeAll();
        connections.add("No connection");
        var labels = choices.stream().map(choice -> choice.getProject().getName() + " / " + choice.getName()
                + " — " + choice.getConnectionConfiguration().getDatabaseName()).toList();
        for (int i = 0; i < choices.size(); i++) {
            var choice = choices.get(i);
            String label = labels.get(i);
            if (Collections.frequency(labels, label) > 1) label += " [" + choice.getId() + "]";
            if (InterlisDataSource.current(choice) == null) label += " (disconnected)";
            connections.add(label);
        }
        connections.select(index + 1);
    }

    private void refreshKeywordPreferences() {
        var preferences = connection == null ? null : connection.getPreferenceStore();
        if (connectionPreferences == preferences) return;
        if (connectionPreferences != null) connectionPreferences.removePropertyChangeListener(keywordStyleListener);
        connectionPreferences = preferences;
        if (connectionPreferences != null) connectionPreferences.addPropertyChangeListener(keywordStyleListener);
        getSourceViewer().invalidateTextPresentation();
    }

    private boolean boldKeywords() {
        var preferences = connectionPreferences == null ? globalPreferences : connectionPreferences;
        return preferences.getBoolean(SQL_FORMAT_BOLD_KEYWORDS);
    }

    private InterlisDataSource activeSession() {
        return connection == null ? null : InterlisDataSource.current(connection);
    }

    /** Whether the editor's selected connection has no live session. */
    public boolean hasDisconnectedConnection() {
        return connection != null && activeSession() == null;
    }

    private IqlProposal.Context context() {
        var viewer = getSourceViewer();
        var document = viewer.getDocument();
        var selection = viewer.getSelectedRange();
        return document == null || selection.x < 0 || selection.y != 0 ? null
                : new IqlProposal.Context(document, selection.x, activeSession(), binding);
    }

    private void dismiss() {
        cancelPendingCompletion();
        hideProposals();
    }

    private void hideProposals() {
        offered = null;
        assistant.hide();
    }

    @Override
    protected void doSetInput(IEditorInput input) throws CoreException {
        cancelPendingCompletion();
        invalidateQuery("");
        super.doSetInput(input);
    }

    void executeQuery() {
        dismiss();
        var session = activeSession();
        if (session == null) return;
        var viewer = getSourceViewer();
        var document = viewer.getDocument();
        var range = viewer.getSelectedRange();
        if (document == null || range.x < 0) return;
        var input = IqlQueryText.from(document.get(), range.x, range.y);
        invalidateQuery("Running IQL…");
        var display = viewer.getTextWidget().getDisplay();
        var job = new QueryJob(session, document, input);
        query = job;
        cancel.setEnabled(true);
        job.addJobChangeListener(new JobChangeAdapter() {
            @Override
            public void done(IJobChangeEvent event) {
                if (!display.isDisposed()) display.asyncExec(() -> finishQuery(job, event.getResult()));
            }
        });
        job.setUser(true);
        job.schedule();
    }

    @Override
    public void doSave(IProgressMonitor monitor) {
        if (getEditorInput() instanceof StringEditorInput) doSaveAs();
        else super.doSave(monitor);
    }

    private void finishQuery(QueryJob job, IStatus status) {
        if (query != job || queryStatus.isDisposed() || activeSession() != job.session
                || getSourceViewer().getDocument() != job.document) return;
        query = null;
        cancel.setEnabled(false);
        if (status.matches(IStatus.CANCEL)) {
            setQueryStatus("IQL query cancelled.");
        } else if (job.failure instanceof Iql.QueryException problem) {
            int start = job.input.documentStart(problem);
            selectAndReveal(start, job.input.documentEnd(problem) - start);
            setQueryStatus(problem.code() + ": " + problem.getMessage());
        } else if (!status.isOK()) {
            setQueryStatus("IQL query failed: " + status.getMessage());
        } else {
            try {
                results.show(job.result);
                setQueryStatus(job.result.rows().size() + (job.result.truncated() ? " rows (preview truncated)" : " rows"));
            } catch (DBException | RuntimeException failure) {
                LOG.error("Cannot display IQL preview", failure);
                invalidateQuery("Cannot display IQL preview: " + failure.getMessage());
            }
        }
    }

    private void invalidateQuery(String message) {
        var previous = query;
        query = null;
        if (previous != null) previous.cancel();
        if (queryStatus == null || queryStatus.isDisposed()) return;
        cancel.setEnabled(false);
        results.clear();
        setQueryStatus(message);
    }

    private void setQueryStatus(String message) {
        queryStatus.setText(message.replace('\n', ' ').replace('\r', ' '));
        queryStatus.setToolTipText(message.isEmpty() ? null : message);
    }

    /** Registers an editor-local listener on the SWT thread and immediately reports the current selection. */
    public void addResultSelectionListener(Consumer<Optional<QuerySelection>> listener) {
        selectionListeners.add(listener);
        listener.accept(resultSelection.filter(selection -> selection.session() == activeSession()));
    }

    /** Removes an editor-local result selection listener on the SWT thread. */
    public void removeResultSelectionListener(Consumer<Optional<QuerySelection>> listener) {
        selectionListeners.remove(listener);
    }

    private void publishResultSelection(Optional<QuerySelection> selection) {
        if (selection.equals(resultSelection)) return;
        resultSelection = selection;
        for (var listener : selectionListeners) listener.accept(selection);
    }

    @Override
    public void dispose() {
        cancelPendingCompletion();
        invalidateQuery("");
        publishResultSelection(Optional.empty());
        selectionListeners.clear();
        for (var registry : registries) registry.removeDataSourceListener(connectionListener);
        super.dispose();
    }

    private static final class QueryJob extends AbstractJob {
        private final InterlisDataSource session;
        private final IDocument document;
        private final IqlQueryText input;
        private IqlResult result;
        private Exception failure;

        QueryJob(InterlisDataSource session, IDocument document, IqlQueryText input) {
            super("Run IQL");
            this.session = session;
            this.document = document;
            this.input = input;
        }

        @Override
        protected IStatus run(DBRProgressMonitor monitor) {
            try {
                result = IqlResult.execute(session, input.text(), monitor);
                return monitor.isCanceled() ? Status.CANCEL_STATUS : Status.OK_STATUS;
            } catch (OperationCancelledException cancelled) {
                return Status.CANCEL_STATUS;
            } catch (Iql.QueryException problem) {
                failure = problem;
                return Status.OK_STATUS;
            } catch (Exception problem) {
                LOG.error("IQL query failed", problem);
                return Status.error(problem.getMessage(), problem);
            }
        }
    }

    private static final class Assistant extends ContentAssistant {
        @Override public void hide() { super.hide(); }
    }

    private final class Processor implements IContentAssistProcessor {
        @Override
        public ICompletionProposal[] computeCompletionProposals(ITextViewer viewer, int offset) {
            var context = context();
            if (context == null || offset != context.caret()) return new ICompletionProposal[0];
            var proposals = IqlProposal.compute(context, IqlEditor.this::context, IqlEditor.this::cancelPendingCompletion);
            offered = proposals.isEmpty() ? null : context;
            return proposals.toArray(ICompletionProposal[]::new);
        }

        @Override public IContextInformation[] computeContextInformation(ITextViewer viewer, int offset) { return null; }
        @Override public char[] getCompletionProposalAutoActivationCharacters() { return null; }
        @Override public char[] getContextInformationAutoActivationCharacters() { return null; }
        @Override public String getErrorMessage() { return null; }
        @Override public IContextInformationValidator getContextInformationValidator() { return null; }
    }
}
