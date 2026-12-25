package guru.interlis.dbeaver.inspector;

import guru.interlis.dbeaver.editor.IqlEditor;
import guru.interlis.dbeaver.inspector.InspectionHistory.Move;
import guru.interlis.dbeaver.inspector.InspectionHistory.ViewState;
import guru.interlis.dbeaver.result.IqlResult;
import guru.interlis.dbeaver.result.QuerySelection;
import guru.interlis.execution.OperationCancelledException;
import guru.interlis.explorer.ObjectInspection.Entry;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.IJobChangeEvent;
import org.eclipse.core.runtime.jobs.JobChangeAdapter;
import org.eclipse.jface.resource.JFaceColors;
import org.eclipse.jface.viewers.ColumnLabelProvider;
import org.eclipse.jface.viewers.ColumnViewerToolTipSupport;
import org.eclipse.jface.viewers.IElementComparer;
import org.eclipse.jface.viewers.ITreeContentProvider;
import org.eclipse.jface.viewers.StructuredSelection;
import org.eclipse.jface.viewers.TreePath;
import org.eclipse.jface.viewers.TreeSelection;
import org.eclipse.jface.viewers.TreeViewer;
import org.eclipse.jface.viewers.TreeViewerColumn;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Color;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Label;
import org.eclipse.ui.IEditorReference;
import org.eclipse.ui.IPartListener2;
import org.eclipse.ui.IWorkbenchPart;
import org.eclipse.ui.IWorkbenchPartReference;
import org.eclipse.ui.part.ViewPart;
import org.jkiss.dbeaver.model.runtime.AbstractJob;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.ui.controls.resultset.ResultSetThemeSettings;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;

public final class ObjectInspectorView extends ViewPart {
    public static final String ID = "guru.interlis.dbeaver.inspector";
    private static final String NO_SELECTION = "No object selected.";
    private static final String DISCONNECTED = "The INTERLIS connection is unavailable.";

    private final Consumer<Optional<QuerySelection>> selectionListener = this::inspect;
    private final InspectionHistory history = new InspectionHistory();
    private final IPartListener2 parts = new IPartListener2() {
        @Override
        public void partActivated(IWorkbenchPartReference part) {
            if (part instanceof IEditorReference && part.getPart(false) instanceof IqlEditor iql) follow(iql);
        }

        @Override
        public void partClosed(IWorkbenchPartReference part) {
            if (part == editorReference) {
                var active = getSite().getPage().getActiveEditor();
                follow(active == editor ? null : active);
            }
        }
    };
    private TreeViewer tree;
    private Button back;
    private Button forward;
    private Label heading;
    private Label note;
    private IqlEditor editor;
    private IWorkbenchPartReference editorReference;
    private LoadJob pending;
    private InspectionRequest.Result shown;

    @Override
    public void createPartControl(Composite parent) {
        var layout = new GridLayout();
        layout.marginWidth = layout.marginHeight = 10;
        layout.verticalSpacing = 8;
        parent.setLayout(layout);
        var actions = new Composite(parent, SWT.NONE);
        var actionLayout = new GridLayout(2, false);
        actionLayout.marginWidth = actionLayout.marginHeight = 0;
        actions.setLayout(actionLayout);
        back = navigationButton(actions, "Back", Move.BACK);
        forward = navigationButton(actions, "Forward", Move.FORWARD);
        heading = new Label(parent, SWT.WRAP);
        heading.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        note = new Label(parent, SWT.WRAP);
        note.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        tree = new TreeViewer(parent, SWT.SINGLE | SWT.FULL_SELECTION | SWT.H_SCROLL | SWT.V_SCROLL);
        tree.getTree().setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        tree.getTree().setHeaderVisible(true);
        tree.setContentProvider(new ITreeContentProvider() {
            @Override public Object[] getElements(Object input) { return ((List<?>) input).toArray(); }
            @Override public Object[] getChildren(Object parent) { return ((Entry) parent).children().toArray(); }
            @Override public boolean hasChildren(Object element) { return ((Entry) element).hasChildren(); }
            @Override public Object getParent(Object element) { return null; }
        });
        tree.setComparer(new IElementComparer() {
            @Override public boolean equals(Object left, Object right) { return path(left).equals(path(right)); }
            @Override public int hashCode(Object element) { return path(element).hashCode(); }
            private Object path(Object element) { return element instanceof Entry entry ? entry.path() : element; }
        });
        column("Attribute", 190, Entry::label, false);
        column("Value", 380, entry -> InspectorLabels.value(entry, shown.plan()), true);
        ColumnViewerToolTipSupport.enableFor(tree);
        var control = tree.getTree();
        control.addListener(SWT.MouseMove, event -> control.setCursor(
                targetAt(event.x, event.y) == null ? null : control.getDisplay().getSystemCursor(SWT.CURSOR_HAND)));
        control.addListener(SWT.MouseExit, event -> control.setCursor(null));
        control.addListener(SWT.MouseUp, event -> {
            if (event.button == 1 && (event.stateMask & SWT.MODIFIER_MASK) == 0) {
                var entry = targetAt(event.x, event.y);
                if (entry != null) {
                    tree.setSelection(new StructuredSelection(entry));
                    followTarget(entry);
                }
            }
        });
        control.addListener(SWT.KeyDown, event -> {
            if ((event.keyCode == SWT.CR || event.keyCode == SWT.KEYPAD_CR) && event.stateMask == 0
                    && tree.getStructuredSelection().getFirstElement() instanceof Entry entry
                    && entry.targetPosition().isPresent()) {
                event.doit = false;
                followTarget(entry);
            }
        });
        show(null, NO_SELECTION, ViewState.EMPTY);
        getSite().getPage().addPartListener(parts);
        follow(getSite().getPage().getActiveEditor());
    }

    private Button navigationButton(Composite parent, String label, Move move) {
        var button = new Button(parent, SWT.PUSH);
        button.setText(label);
        button.addListener(SWT.Selection, event -> schedule(history.go(move)));
        return button;
    }

    private void column(String name, int width, Function<Entry, String> text, boolean valueColumn) {
        var column = new TreeViewerColumn(tree, SWT.NONE);
        column.getColumn().setText(name);
        column.getColumn().setWidth(width);
        column.setLabelProvider(new ColumnLabelProvider() {
            @Override public String getText(Object element) { return text.apply((Entry) element); }
            @Override public Color getForeground(Object element) {
                if (!valueColumn) return null;
                var entry = (Entry) element;
                if (InspectorLabels.isMissing(entry)) return ResultSetThemeSettings.instance.foregroundNull;
                return entry.targetPosition().isPresent()
                        ? JFaceColors.getHyperlinkText(tree.getControl().getDisplay()) : null;
            }
            @Override public String getToolTipText(Object element) {
                return valueColumn && InspectorLabels.isMissing((Entry) element) ? IqlResult.MISSING_TOOLTIP : null;
            }
        });
    }

    private Entry targetAt(int x, int y) {
        var point = new Point(x, y);
        var item = tree.getTree().getItem(point);
        return item != null && item.getBounds(1).contains(point) && item.getData() instanceof Entry entry
                && entry.targetPosition().isPresent() ? entry : null;
    }

    private void followTarget(Entry entry) {
        schedule(history.follow(entry.targetPosition().orElseThrow()));
    }

    private void follow(IWorkbenchPart part) {
        var next = part instanceof IqlEditor iql ? iql : null;
        if (next == editor) return;
        if (editor != null) editor.removeResultSelectionListener(selectionListener);
        editor = next;
        editorReference = editor == null ? null : getSite().getPage().getReference(editor);
        if (editor == null) inspect(Optional.empty());
        else editor.addResultSelectionListener(selectionListener);
    }

    private void inspect(Optional<QuerySelection> selected) {
        cancelLoad();
        history.clear();
        if (selected.isEmpty()) {
            show(null, editor != null && editor.hasDisconnectedConnection() ? DISCONNECTED : NO_SELECTION, ViewState.EMPTY);
            return;
        }
        var selection = selected.get();
        var occurrence = selection.occurrence();
        if (occurrence.isEmpty()) {
            show(null, "The selected row has no unique object.", ViewState.EMPTY);
            return;
        }
        var request = new InspectionRequest(selection.session(), occurrence.get());
        if (!request.isConnected()) {
            show(null, DISCONNECTED, ViewState.EMPTY);
            return;
        }
        var load = history.start(request);
        show(null, "Loading object…", ViewState.EMPTY);
        schedule(load);
    }

    private void schedule(InspectionHistory.Load load) {
        if (load == null) return;
        if (!load.request().isConnected()) {
            history.clear();
            show(null, DISCONNECTED, ViewState.EMPTY);
            return;
        }
        if (shown != null) updateNote("Loading object…");
        var job = new LoadJob(load);
        pending = job;
        updateButtons();
        var display = tree.getControl().getDisplay();
        job.addJobChangeListener(new JobChangeAdapter() {
            @Override
            public void done(IJobChangeEvent event) {
                var status = event.getResult();
                if (!display.isDisposed()) display.asyncExec(() -> finish(job, status));
            }
        });
        job.schedule();
    }

    private void finish(LoadJob job, IStatus status) {
        if (tree.getControl().isDisposed() || pending != job) return;
        pending = null;
        var result = status.isOK() ? job.result.orElse(null) : null;
        if (history.finish(job.load, result != null, viewState())) {
            show(result, "", job.load.restore());
            return;
        }
        if (!job.load.request().isConnected()) {
            history.clear();
            show(null, DISCONNECTED, ViewState.EMPTY);
            return;
        }
        var message = status.matches(IStatus.CANCEL) ? "Object loading cancelled."
                : status.isOK() ? "The object is unavailable." : "Unable to load the object.";
        if (shown == null) show(null, message, ViewState.EMPTY);
        else updateNote(message);
        updateButtons();
    }

    private ViewState viewState() {
        var expanded = Arrays.stream(tree.getExpandedTreePaths())
                .map(path -> ((Entry) path.getLastSegment()).path()).toList();
        var selected = (Entry) tree.getStructuredSelection().getFirstElement();
        return new ViewState(expanded, selected == null ? null : selected.path());
    }

    private void show(InspectionRequest.Result result, String message, ViewState state) {
        shown = result;
        String title = message;
        if (result != null) {
            var type = result.plan().object(result.object().object().type()).orElseThrow();
            title = type.name().declared() + " — " + InspectorLabels.identity(result.object());
        }
        heading.setText(title);
        tree.getTree().setCursor(null);
        tree.setInput(result == null ? null : result.roots());
        if (result != null) {
            var expanded = state.expanded().stream().map(result::pathTo).filter(path -> !path.isEmpty())
                    .map(path -> new TreePath(path.toArray())).toArray(TreePath[]::new);
            tree.setExpandedTreePaths(expanded);
            var selection = state.selection() == null ? result.reveal() : result.pathTo(state.selection());
            tree.setSelection(selection.isEmpty() ? StructuredSelection.EMPTY
                    : new TreeSelection(new TreePath(selection.toArray())), true);
        }
        updateNote("");
        updateButtons();
    }

    private void updateNote(String message) {
        var limit = shown != null && shown.linksLimited() ? "Additional relationships are not shown." : "";
        var text = message.isEmpty() ? limit : limit.isEmpty() ? message : message + "\n" + limit;
        note.setText(text);
        ((GridData) note.getLayoutData()).exclude = text.isEmpty();
        note.setVisible(!text.isEmpty());
        heading.getParent().layout();
    }

    private void updateButtons() {
        back.setEnabled(history.canGo(Move.BACK));
        forward.setEnabled(history.canGo(Move.FORWARD));
    }

    private void cancelLoad() {
        var job = pending;
        pending = null;
        if (job != null) job.cancel();
    }

    @Override
    public void setFocus() {
        tree.getControl().setFocus();
    }

    @Override
    public void dispose() {
        getSite().getPage().removePartListener(parts);
        if (editor != null) editor.removeResultSelectionListener(selectionListener);
        editor = null;
        editorReference = null;
        cancelLoad();
        history.clear();
        super.dispose();
    }

    private static final class LoadJob extends AbstractJob {
        private final InspectionHistory.Load load;
        private Optional<InspectionRequest.Result> result;

        LoadJob(InspectionHistory.Load load) {
            super("Load INTERLIS object");
            this.load = load;
        }

        @Override
        protected IStatus run(DBRProgressMonitor monitor) {
            try {
                result = load.request().load(monitor);
                return monitor.isCanceled() ? Status.CANCEL_STATUS : Status.OK_STATUS;
            } catch (OperationCancelledException cancelled) {
                return Status.CANCEL_STATUS;
            } catch (SQLException | RuntimeException failure) {
                return Status.error("Cannot load the selected INTERLIS object", failure);
            }
        }
    }
}
