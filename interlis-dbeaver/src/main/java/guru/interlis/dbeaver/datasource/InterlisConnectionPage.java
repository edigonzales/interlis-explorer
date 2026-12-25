package guru.interlis.dbeaver.datasource;

import guru.interlis.execution.CancellationToken;
import guru.interlis.execution.OperationCancelledException;
import guru.interlis.repository.ModelSourceLocations;
import guru.interlis.xtf.XtfHeaderProbe;
import guru.interlis.xtf24.Xtf24Limits;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.IJobChangeEvent;
import org.eclipse.core.runtime.jobs.JobChangeAdapter;
import org.eclipse.jface.dialogs.DialogPage;
import org.eclipse.jface.resource.JFaceResources;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.DirectoryDialog;
import org.eclipse.swt.widgets.FileDialog;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Text;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.model.runtime.AbstractJob;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.ui.IDataSourceConnectionEditor;
import org.jkiss.dbeaver.ui.IDataSourceConnectionEditorSite;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;

public final class InterlisConnectionPage extends DialogPage implements IDataSourceConnectionEditor {
    private IDataSourceConnectionEditorSite site;
    private ConnectionSettings loaded;
    private Text delivery;
    private Text models;
    private Text sources;
    private Button showSources;
    private Composite options;
    private Button check;
    private Label checkStatus;
    private AbstractJob headerCheck;
    private long revision;

    @Override
    public void setSite(IDataSourceConnectionEditorSite site) {
        this.site = site;
    }

    @Override
    public void createControl(Composite parent) {
        var form = new Composite(parent, SWT.NONE);
        var formLayout = new GridLayout();
        formLayout.marginWidth = 10;
        formLayout.marginHeight = 8;
        formLayout.verticalSpacing = 14;
        form.setLayout(formLayout);
        var captions = new ArrayList<Label>();
        var fileSection = section(form, "XTF file");
        delivery = browseRow(fileSection, captions, "Path:", null,
                field -> chooseFile(field, "Select XTF file", "*.xtf", false));
        var checkRow = new Composite(fileSection, SWT.NONE);
        var checkLayout = new GridLayout(2, false);
        checkLayout.marginWidth = checkLayout.marginHeight = 0;
        checkRow.setLayout(checkLayout);
        checkRow.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        check = new Button(checkRow, SWT.PUSH);
        check.setText("Check XTF");
        check.setLayoutData(new GridData(SWT.BEGINNING, SWT.TOP, false, false));
        check.setToolTipText("Read the XTF header and list its models.");
        check.addListener(SWT.Selection, event -> checkHeader());
        checkStatus = new Label(checkRow, SWT.WRAP);
        var statusLayout = new GridData(SWT.FILL, SWT.CENTER, true, false);
        statusLayout.widthHint = 320;
        statusLayout.minimumWidth = 0;
        checkStatus.setLayoutData(statusLayout);
        hint(fileSection, "Check XTF reads the header only. Test Connection performs a full import.");
        delivery.addModifyListener(event -> {
            cancelHeaderCheck();
            check.setEnabled(!delivery.getText().isBlank());
            showCheckStatus("", false);
        });

        var modelSection = section(form, "Model sources");
        hint(modelSection, "DBeaver looks for models next to the XTF file first, then in any folders "
                + "or model repositories you add.\nThe last place searched is " + ModelSourceLocations.PUBLIC_REPOSITORY);

        showSources = new Button(modelSection, SWT.CHECK);
        showSources.setText("Show model source options");
        options = new Composite(modelSection, SWT.NONE);
        var optionsLayout = new GridLayout();
        optionsLayout.marginWidth = 0;
        optionsLayout.marginHeight = 0;
        optionsLayout.verticalSpacing = 10;
        options.setLayout(optionsLayout);
        var optionsData = new GridData(SWT.FILL, SWT.TOP, true, false);
        optionsData.exclude = true;
        options.setLayoutData(optionsData);
        options.setVisible(false);
        showSources.addListener(SWT.Selection, event -> showModelOptions(showSources.getSelection()));

        sources = browseRow(options, captions, "Extra model sources:",
                "Optional: one folder, repository URL or XML index per line. Relative paths start in the XTF folder.", field -> {
            var dialog = new DirectoryDialog(form.getShell());
            dialog.setText("Select model directory");
            append(field, dialog.open());
        });
        models = browseRow(options, captions, "Explicit ILI files:",
                "Optional: choose specific model files, one per line.",
                field -> chooseFile(field, "Select ILI model", "*.ili", true));

        int labelWidth = captions.stream().mapToInt(label -> label.computeSize(SWT.DEFAULT, SWT.DEFAULT).x).max().orElse(0);
        captions.forEach(label -> ((GridData) label.getLayoutData()).widthHint = labelWidth);
        form.addDisposeListener(event -> cancelHeaderCheck());
        setControl(form);
    }

    private static Composite section(Composite parent, String title) {
        var section = new Composite(parent, SWT.NONE);
        var grid = new GridLayout();
        grid.marginWidth = grid.marginHeight = 0;
        grid.verticalSpacing = 6;
        section.setLayout(grid);
        section.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        var heading = new Label(section, SWT.NONE);
        heading.setText(title);
        heading.setFont(JFaceResources.getFontRegistry().getBold(JFaceResources.DEFAULT_FONT));

        var fields = new Composite(section, SWT.NONE);
        var fieldsLayout = new GridLayout();
        fieldsLayout.marginWidth = fieldsLayout.marginHeight = 0;
        fields.setLayout(fieldsLayout);
        var fieldsData = new GridData(SWT.FILL, SWT.TOP, true, false);
        fieldsData.horizontalIndent = 12;
        fields.setLayoutData(fieldsData);
        return fields;
    }

    private Text browseRow(Composite parent, List<Label> captions, String label, String help,
                           Consumer<Text> action) {
        var row = new Composite(parent, SWT.NONE);
        var grid = new GridLayout(3, false);
        grid.marginWidth = 0;
        grid.marginHeight = 0;
        row.setLayout(grid);
        row.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        boolean multiline = help != null;
        int vertical = multiline ? SWT.TOP : SWT.CENTER;

        var caption = new Label(row, SWT.NONE);
        caption.setText(label);
        caption.setLayoutData(new GridData(SWT.BEGINNING, vertical, false, false, 1, multiline ? 2 : 1));
        captions.add(caption);

        var text = new Text(row, SWT.BORDER | (multiline ? SWT.MULTI | SWT.V_SCROLL : SWT.SINGLE));
        var layout = new GridData(SWT.FILL, vertical, true, false);
        layout.widthHint = 320;
        layout.minimumWidth = 64;
        if (multiline) layout.heightHint = 3 * text.getLineHeight();
        text.setLayoutData(layout);
        text.addModifyListener(event -> site.updateButtons());

        var button = new Button(row, SWT.PUSH);
        button.setText("Browse…");
        button.setLayoutData(new GridData(SWT.FILL, vertical, false, false));
        button.addListener(SWT.Selection, event -> action.accept(text));
        if (multiline) hint(row, help, 2);
        return text;
    }

    private static void hint(Composite parent, String message) {
        hint(parent, message, 1);
    }

    private static void hint(Composite parent, String message, int columns) {
        var hint = new Label(parent, SWT.WRAP);
        hint.setText(message);
        var data = new GridData(SWT.FILL, SWT.CENTER, true, false, columns, 1);
        data.widthHint = 320;
        data.minimumWidth = 0;
        hint.setLayoutData(data);
    }

    private void showModelOptions(boolean visible) {
        showSources.setSelection(visible);
        ((GridData) options.getLayoutData()).exclude = !visible;
        options.setVisible(visible);
        layoutForm(visible);
    }

    private void layoutForm(boolean grow) {
        var shell = getControl().getShell();
        shell.layout(true, true);
        if (grow && shell.isVisible()) {
            var size = shell.getSize();
            var area = shell.getMonitor().getClientArea();
            int height = Math.min(shell.computeSize(size.x, SWT.DEFAULT).y, area.height);
            if (height > size.y) {
                var bounds = shell.getBounds();
                shell.setBounds(bounds.x, Math.min(bounds.y, area.y + area.height - height), size.x, height);
            }
        }
    }

    private void showCheckStatus(String message, boolean grow) {
        if (checkStatus.getText().equals(message)) return;
        checkStatus.setText(message);
        checkStatus.setToolTipText(message.isEmpty() ? null : message);
        layoutForm(grow);
    }

    private void cancelHeaderCheck() {
        revision++;
        var previous = headerCheck;
        headerCheck = null;
        if (previous != null) previous.cancel();
    }

    private static void chooseFile(Text field, String title, String extension, boolean append) {
        var dialog = new FileDialog(field.getShell(), SWT.OPEN);
        dialog.setText(title);
        dialog.setFilterExtensions(new String[]{extension});
        String path = dialog.open();
        if (append) append(field, path);
        else if (path != null) field.setText(path);
    }

    private static void append(Text field, String path) {
        if (path == null) return;
        var previous = field.getText().stripTrailing();
        field.setText(previous.isEmpty() ? path : previous + System.lineSeparator() + path);
    }

    static XtfHeaderProbe.Header inspectHeader(Path path, CancellationToken cancellation)
            throws IOException, XtfHeaderProbe.InvalidHeader {
        try (var input = Files.newInputStream(path)) {
            return XtfHeaderProbe.inspect(input, Xtf24Limits.defaults().maxIdentifierCodeUnits(), cancellation);
        }
    }

    private void checkHeader() {
        final Path path;
        try {
            path = settings().deliveryPath();
        } catch (IllegalArgumentException failure) {
            showCheckStatus(failure.getMessage(), true);
            return;
        }
        long requested = ++revision;
        check.setEnabled(false);
        showCheckStatus("Reading XTF header…", false);
        var display = check.getDisplay();
        headerCheck = new AbstractJob("Check XTF header") {
            @Override
            protected IStatus run(DBRProgressMonitor monitor) {
                String message;
                try {
                    var header = inspectHeader(path, monitor::isCanceled);
                    message = "Header readable: " + header.models().entrySet().stream()
                            .limit(8).map(entry -> entry.getKey() + entry.getValue()
                                    .map(version -> " (" + version + ")").orElse(""))
                            .collect(Collectors.joining(", ")) + (header.models().size() > 8 ? ", …" : "")
                            + ". Data has not been checked or imported.";
                } catch (OperationCancelledException cancelled) {
                    return Status.CANCEL_STATUS;
                } catch (IOException | XtfHeaderProbe.InvalidHeader failure) {
                    message = "Cannot read XTF header: " + failure.getMessage();
                }
                var result = message;
                if (!display.isDisposed()) display.asyncExec(() -> {
                    if (check.isDisposed() || revision != requested) return;
                    headerCheck = null;
                    check.setEnabled(true);
                    showCheckStatus(result, true);
                });
                return Status.OK_STATUS;
            }
        };
        headerCheck.setUser(true);
        headerCheck.addJobChangeListener(new JobChangeAdapter() {
            @Override
            public void done(IJobChangeEvent event) {
                if (event.getResult().getSeverity() != IStatus.CANCEL || display.isDisposed()) return;
                display.asyncExec(() -> {
                    if (check.isDisposed() || revision != requested) return;
                    headerCheck = null;
                    check.setEnabled(true);
                    showCheckStatus("XTF header check cancelled.", false);
                });
            }
        });
        headerCheck.schedule();
    }

    @Override
    public boolean isComplete() {
        if (loaded == null) return false;
        if (delivery.getText().isBlank()) {
            setErrorMessage(null);
            return false;
        }
        try {
            var values = settings();
            var base = values.deliveryPath().getParent();
            values.modelPaths(base);
            values.repositoryConfig(base);
            setErrorMessage(null);
            return true;
        } catch (IllegalArgumentException invalid) {
            setErrorMessage(invalid.getMessage());
            return false;
        }
    }

    @Override
    public void loadSettings() {
        var values = ConnectionSettings.read(site.getActiveDataSource().getConnectionConfiguration());
        loaded = null;
        delivery.setText(values.delivery());
        models.setText(values.models());
        sources.setText(values.modelSources());
        loaded = values;
        showModelOptions(!values.models().isBlank() || !values.modelSources().isBlank());
        site.updateButtons();
    }

    @Override
    public void saveSettings(DBPDataSourceContainer container) {
        var configuration = container.getConnectionConfiguration();
        settings().save(configuration);
        configuration.setUrl(configuration.getDatabaseName());
        container.setConnectionReadOnly(true);
    }

    private ConnectionSettings settings() {
        return new ConnectionSettings(delivery.getText(), models.getText(), sources.getText());
    }
}
