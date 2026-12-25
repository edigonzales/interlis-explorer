package guru.interlis.dbeaver.datasource;

import org.eclipse.jface.dialogs.DialogPage;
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
import org.jkiss.dbeaver.ui.IDataSourceConnectionEditor;
import org.jkiss.dbeaver.ui.IDataSourceConnectionEditorSite;

public final class InterlisConnectionPage extends DialogPage implements IDataSourceConnectionEditor {
    private IDataSourceConnectionEditorSite site;
    private Text delivery;
    private Text models;
    private Text directories;
    private Text repositories;

    @Override
    public void setSite(IDataSourceConnectionEditorSite site) {
        this.site = site;
    }

    @Override
    public void createControl(Composite parent) {
        var form = new Composite(parent, SWT.NONE);
        form.setLayout(new GridLayout(3, false));
        delivery = field(form, "XTF file", false, true);
        browse(form, () -> chooseFile(delivery, "Select XTF delivery", "*.xtf", false));
        models = field(form, "ILI files (one per line)", true, true);
        browse(form, () -> chooseFile(models, "Select ILI model", "*.ili", true));
        directories = field(form, "Model directories (one per line)", true, true);
        browse(form, () -> {
            var dialog = new DirectoryDialog(form.getShell());
            dialog.setText("Select model directory");
            append(directories, dialog.open());
        });
        repositories = field(form, "Repository URLs (one per line)", true, false);
        var hint = new Label(form, SWT.WRAP);
        hint.setText("Leave repositories empty to work offline. Relative model paths are resolved next to the XTF file.");
        hint.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false, 3, 1));
        setControl(form);
    }

    private Text field(Composite parent, String label, boolean multiline, boolean browse) {
        var caption = new Label(parent, SWT.NONE);
        caption.setText(label);
        caption.setLayoutData(new GridData(SWT.BEGINNING, SWT.TOP, false, false));
        int style = SWT.BORDER | (multiline ? SWT.MULTI | SWT.V_SCROLL : SWT.SINGLE);
        var text = new Text(parent, style);
        var layout = new GridData(SWT.FILL, SWT.TOP, true, false, browse ? 1 : 2, 1);
        if (multiline) layout.heightHint = 3 * text.getLineHeight();
        text.setLayoutData(layout);
        text.addModifyListener(event -> site.updateButtons());
        return text;
    }

    private static void browse(Composite parent, Runnable action) {
        var button = new Button(parent, SWT.PUSH);
        button.setText("Browse…");
        button.setLayoutData(new GridData(SWT.FILL, SWT.TOP, false, false));
        button.addListener(SWT.Selection, event -> action.run());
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

    @Override
    public boolean isComplete() {
        if (repositories == null) return false;
        if (delivery.getText().isBlank()) {
            setErrorMessage(null);
            return false;
        }
        try {
            var values = settings();
            var base = values.deliveryPath().getParent();
            values.modelPaths(base);
            values.searchDirectories(base);
            values.repositoryConfig();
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
        delivery.setText(values.delivery());
        models.setText(values.models());
        directories.setText(values.directories());
        repositories.setText(values.repositories());
    }

    @Override
    public void saveSettings(DBPDataSourceContainer container) {
        var configuration = container.getConnectionConfiguration();
        settings().save(configuration);
        configuration.setUrl(configuration.getDatabaseName());
        container.setConnectionReadOnly(true);
    }

    private ConnectionSettings settings() {
        return new ConnectionSettings(delivery.getText(), models.getText(), directories.getText(), repositories.getText());
    }
}
