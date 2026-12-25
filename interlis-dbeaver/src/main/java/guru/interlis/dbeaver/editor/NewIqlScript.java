package guru.interlis.dbeaver.editor;

import guru.interlis.dbeaver.datasource.NavigatorEntry;
import guru.interlis.model.QualifiedName;
import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.commands.ExecutionException;
import org.eclipse.core.expressions.PropertyTester;
import org.eclipse.jface.viewers.IStructuredSelection;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.FileDialog;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.PartInitException;
import org.eclipse.ui.handlers.HandlerUtil;
import org.eclipse.ui.ide.IDE;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.model.navigator.DBNDatabaseNode;
import org.jkiss.dbeaver.ui.editors.StringEditorInput;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

public final class NewIqlScript extends AbstractHandler {
    static boolean isInterlis(DBPDataSourceContainer connection) {
        return connection != null && "guru.interlis.dbeaver.xtf".equals(connection.getDriver().getProviderId());
    }

    public static final class SelectionTester extends PropertyTester {
        @Override
        public boolean test(Object receiver, String property, Object[] args, Object expectedValue) {
            if (!(receiver instanceof DBNDatabaseNode node) || !isInterlis(node.getDataSourceContainer())) return false;
            return !"interlisClass".equals(property) || node.getObject() instanceof NavigatorEntry entry
                    && entry.queryClass() != null && entry.getDataSource().activePlan() != null;
        }
    }

    @Override
    public Object execute(ExecutionEvent event) throws ExecutionException {
        if (!(HandlerUtil.getCurrentSelection(event) instanceof IStructuredSelection selection)
                || !(selection.getFirstElement() instanceof DBNDatabaseNode node)
                || !isInterlis(node.getDataSourceContainer())) return null;

        var connection = node.getDataSourceContainer();
        var className = node.getObject() instanceof NavigatorEntry entry ? entry.queryClass() : null;
        if ("guru.interlis.dbeaver.browseObjects".equals(event.getCommand().getId())) {
            if (className == null) return null;
            try {
                var input = new StringEditorInput(className.last() + ".iql",
                        "SELECT *\nFROM " + className + "\n", false, "UTF-8");
                var editor = (IqlEditor) HandlerUtil.getActiveWorkbenchWindowChecked(event).getActivePage()
                        .openEditor(input, "guru.interlis.dbeaver.iqlEditor");
                editor.selectConnection(connection);
                editor.executeQuery();
            } catch (PartInitException failure) {
                throw new ExecutionException("Cannot browse " + className, failure);
            }
            return null;
        }
        var dialog = new FileDialog(HandlerUtil.getActiveShell(event), SWT.SAVE);
        dialog.setText("New IQL Script");
        dialog.setFilterExtensions(new String[]{"*.iql"});
        dialog.setFileName(className == null ? "query.iql" : className.last() + ".iql");
        String chosen = dialog.open();
        if (chosen == null) return null;
        if (!chosen.toLowerCase(Locale.ROOT).endsWith(".iql")) chosen += ".iql";

        try {
            var window = HandlerUtil.getActiveWorkbenchWindowChecked(event);
            create(window.getActivePage(), Path.of(chosen), connection, className);
        } catch (IOException | PartInitException failure) {
            throw new ExecutionException("Cannot create IQL script: " + chosen, failure);
        }
        return null;
    }

    private static void create(IWorkbenchPage page, Path file, DBPDataSourceContainer connection,
                               QualifiedName className) throws IOException, PartInitException {
        Files.writeString(file, className == null ? "" : "SELECT *\nFROM " + className + "\n",
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        var editor = IDE.openEditor(page, file.toUri(), "guru.interlis.dbeaver.iqlEditor", true);
        ((IqlEditor) editor).selectConnection(connection);
    }
}
