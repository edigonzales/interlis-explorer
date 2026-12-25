package guru.interlis.dbeaver.result;

import guru.interlis.dbeaver.datasource.InterlisDataSource;
import guru.interlis.dbeaver.inspector.ObjectInspectorView;
import org.eclipse.jface.dialogs.ErrorDialog;
import org.eclipse.jface.viewers.SelectionChangedEvent;
import org.eclipse.jface.window.DefaultToolTip;
import org.eclipse.jface.window.ToolTip;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Text;
import org.eclipse.ui.IWorkbenchPartSite;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.PartInitException;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.model.app.DBPProject;
import org.jkiss.dbeaver.model.data.DBDAttributeBinding;
import org.jkiss.dbeaver.model.data.DBDAttributeBindingMeta;
import org.jkiss.dbeaver.model.data.DBDDataFilter;
import org.jkiss.dbeaver.model.data.DBDDataReceiver;
import org.jkiss.dbeaver.model.data.DBDDisplayFormat;
import org.jkiss.dbeaver.model.data.DBDPseudoAttribute;
import org.jkiss.dbeaver.model.data.DBDPseudoAttributeType;
import org.jkiss.dbeaver.model.exec.DBCExecutionContext;
import org.jkiss.dbeaver.model.exec.DBCExecutionPurpose;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.model.runtime.VoidProgressMonitor;
import org.jkiss.dbeaver.model.struct.DBSDataContainer;
import org.jkiss.dbeaver.ui.controls.findandreplace.SearchQuickFilterInfo;
import org.jkiss.dbeaver.ui.controls.lightgrid.LightGrid;
import org.jkiss.dbeaver.ui.controls.resultset.IResultSetContainer;
import org.jkiss.dbeaver.ui.controls.resultset.IResultSetDecorator;
import org.jkiss.dbeaver.ui.controls.resultset.IResultSetDisplayFormatProvider;
import org.jkiss.dbeaver.ui.controls.resultset.IResultSetListener;
import org.jkiss.dbeaver.ui.controls.resultset.ResultSetDecoratorBase;
import org.jkiss.dbeaver.ui.controls.resultset.ResultSetPresentationDescriptor;
import org.jkiss.dbeaver.ui.controls.resultset.ResultSetRow;
import org.jkiss.dbeaver.ui.controls.resultset.ResultSetViewer;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** SWT-thread owner of the native read-only grid and its selection notifications. */
public final class IqlResultGrid implements IResultSetContainer {
    private final ResultSetViewer viewer;
    private final Text filter;
    private final Consumer<Optional<QuerySelection>> selectionListener;
    private IqlResultData data;
    private List<Object[]> previewRows = List.of();
    private DBDAttributeBinding lastSortColumn;
    private boolean replacingRows;
    private LightGrid tooltipGrid;
    private DefaultToolTip missingToolTip;

    public IqlResultGrid(Composite parent, IWorkbenchPartSite site,
                         Consumer<Optional<QuerySelection>> selectionListener) {
        this.selectionListener = selectionListener;
        var layout = new GridLayout();
        layout.marginWidth = layout.marginHeight = 0;
        parent.setLayout(layout);
        var actions = new Composite(parent, SWT.NONE);
        var actionLayout = new GridLayout(2, false);
        actionLayout.marginWidth = actionLayout.marginHeight = 0;
        actions.setLayout(actionLayout);
        actions.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        filter = new Text(actions, SWT.SEARCH | SWT.ICON_SEARCH | SWT.ICON_CANCEL);
        filter.setMessage("Filter preview");
        filter.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        filter.setEnabled(false);
        var inspect = new Button(actions, SWT.PUSH);
        inspect.setText("Open in Object Inspector");
        inspect.addListener(SWT.Selection, event -> {
            try {
                site.getPage().showView(ObjectInspectorView.ID, null, IWorkbenchPage.VIEW_VISIBLE);
            } catch (PartInitException failure) {
                ErrorDialog.openError(site.getShell(), "INTERLIS Object Inspector", null, failure.getStatus());
            }
        });
        viewer = new ResultSetViewer(parent, site, this) {
            @Override
            public void toggleSortOrder(DBDAttributeBinding attribute, ColumnOrder order) {
                hideMissingToolTip();
                super.toggleSortOrder(attribute, order);
                lastSortColumn = attribute;
                // Local sorting restores grid positions without emitting a selection event.
                publishSelection();
            }

            @Override
            public boolean switchPresentation(ResultSetPresentationDescriptor descriptor) {
                hideMissingToolTip();
                boolean switched = super.switchPresentation(descriptor);
                if (switched) installMissingToolTip(getActivePresentation().getControl());
                return switched;
            }
        };
        viewer.getControl().setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        filter.addModifyListener(event -> filterPreview());
        viewer.addListener(new IResultSetListener() {
            @Override
            public void onModelPrepared() {
                for (var attribute : viewer.getModel().getAttributes()) {
                    switch (attribute.getMetaAttribute()) {
                        case IqlResultData.IdentityColumn identity -> {
                            if (attribute instanceof DBDAttributeBindingMeta binding) {
                                binding.setPseudoAttribute(new DBDPseudoAttribute(DBDPseudoAttributeType.OTHER,
                                        identity.getName(), null, null, null, false, null));
                            }
                            viewer.getModel().setAttributeVisibility(attribute, false);
                        }
                        case IqlResultData.Column column -> column.configureDisplay(attribute);
                        default -> {}
                    }
                }
            }

            @Override public void handleResultSetLoad() { publishSelection(); }
            @Override public void handleResultSetChange() { publishSelection(); }
            @Override public void handleResultSetSelectionChange(SelectionChangedEvent event) { publishSelection(); }
        });
    }

    private void filterPreview() {
        if (data == null) return;
        hideMissingToolTip();
        var model = viewer.getModel();
        var attributes = List.copyOf(model.getVisibleAttributes());
        var presentation = viewer.getActivePresentation();
        var format = presentation instanceof IResultSetDisplayFormatProvider provider
                ? provider.getDefaultDisplayFormat() : DBDDisplayFormat.UI;
        // Match the spreadsheet's numeric format override as well as its default cell format.
        boolean nativeNumbers = viewer.getPreferenceStore().getBoolean("resultset.format.numeric.native");
        var text = filter.getText();
        var search = new SearchQuickFilterInfo(text, false, false, false);
        var matching = text.isEmpty() ? previewRows : previewRows.stream()
                .filter(values -> IqlResultData.matches(values, attributes, search, format, nativeNumbers)).toList();
        var selected = viewer.getSelection().getSelectedRows().stream()
                .flatMap(row -> data.rowIdentity(row.getValues()).stream()).collect(Collectors.toSet());
        var ordering = model.getDataFilter().getOrderConstraints();
        replacingRows = true;
        try {
            // QuickFilter compares raw toString() values. Replace just the local rows and keep the same bindings.
            model.setData(new VoidProgressMonitor(), matching);
            for (var attribute : model.getAttributes()) {
                if (model.getVisibleAttributes().contains(attribute) != attributes.contains(attribute)) {
                    model.setAttributeVisibility(attribute, attributes.contains(attribute));
                }
            }
            for (var order : ordering) {
                var constraint = model.getDataFilter().getConstraint(order.getAttribute(), false);
                constraint.setOrderPosition(order.getOrderPosition());
                constraint.setOrderDescending(order.isOrderDescending());
            }
            if (lastSortColumn != null) model.resetOrdering(lastSortColumn);

            var retained = model.getAllRows().stream()
                    .filter(row -> data.rowIdentity(row.getValues()).filter(selected::contains).isPresent()).toList();
            viewer.setCurrentRow(retained.isEmpty() ? null : retained.getFirst());
            viewer.redrawData(true, true);
            if (presentation.getControl() instanceof LightGrid grid) {
                grid.deselectAll();
                int[] positions = retained.stream().mapToInt(ResultSetRow::getVisualNumber).toArray();
                viewer.setSelectedRecords(positions);
                if (!viewer.isRecordMode()) grid.select(positions);
                else if (!retained.isEmpty() && grid.getItemCount() > 0) grid.select(0);
                grid.redraw();
            }
        } finally {
            replacingRows = false;
        }
        publishSelection();
    }

    public void show(IqlResult result) throws DBException {
        data = new IqlResultData(result);
        // No JDBC work here: the viewer's receiver only copies the detached preview.
        try (var session = getExecutionContext().openSession(new VoidProgressMonitor(),
                DBCExecutionPurpose.UTIL, "IQL preview")) {
            DBDDataReceiver receiver = viewer.getDataReceiver();
            data.readData(null, session, receiver, null, 0, 0, 0, 0);
        }
        previewRows = viewer.getModel().getAllRows().stream().map(ResultSetRow::getValues).toList();
        installMissingToolTip(viewer.getActivePresentation().getControl());
        filter.setEnabled(true);
        publishSelection();
    }

    public void clear() {
        if (viewer.getControl().isDisposed()) return;
        hideMissingToolTip();
        var previous = data;
        data = null;
        previewRows = List.of();
        lastSortColumn = null;
        filter.setText("");
        filter.setEnabled(false);
        viewer.getModel().setQuickFilter(null);
        if (previous != null) {
            viewer.clearData(true);
            viewer.showEmptyPresentation();
        }
        selectionListener.accept(Optional.empty());
    }

    private void installMissingToolTip(Control control) {
        if (!(control instanceof LightGrid grid) || grid == tooltipGrid) return;
        tooltipGrid = grid;
        missingToolTip = new DefaultToolTip(grid, ToolTip.NO_RECREATE, false) {
            @Override protected Object getToolTipArea(Event event) {
                if (data == null || grid != tooltipGrid) return null;
                var position = grid.getCell(new Point(event.x, event.y));
                if (position == null) return null;
                var cell = grid.posToCell(position);
                if (cell == null) return null;
                Object column = cell.getColumn().getElement();
                Object row = cell.getRow().getElement();
                if (viewer.isRecordMode()) {
                    Object record = column;
                    column = row;
                    row = record;
                }
                return column instanceof DBDAttributeBinding binding
                        && binding.getMetaAttribute() instanceof IqlResultData.Column
                        && row instanceof ResultSetRow record
                        && data.isMissing(record.getValues(), binding.getOrdinalPosition()) ? position : null;
            }
        };
        missingToolTip.setText(IqlResult.MISSING_TOOLTIP);
        missingToolTip.setPopupDelay(500);
        missingToolTip.setShift(new Point(10, 20));
        var tip = missingToolTip;
        grid.addListener(SWT.MouseWheel, event -> tip.hide());
    }

    private void hideMissingToolTip() {
        if (tooltipGrid != null && !tooltipGrid.isDisposed()) missingToolTip.hide();
    }

    private void publishSelection() {
        if (replacingRows || viewer.getControl().isDisposed()) return;
        var selection = Optional.<QuerySelection>empty();
        if (data != null) {
            InterlisDataSource source = data.getDataSource();
            var rows = viewer.getSelection().getSelectedRows();
            if (InterlisDataSource.current(source.getContainer()) == source && rows.size() == 1) {
                var row = rows.getFirst();
                if (viewer.getModel().getAllRows().stream().anyMatch(visible -> visible == row)) {
                    selection = data.selection(row.getValues());
                }
            }
        }
        selectionListener.accept(selection);
    }

    @Override public DBPProject getProject() {
        return data == null ? null : data.getDataSource().getContainer().getProject();
    }
    @Override public DBCExecutionContext getExecutionContext() {
        return data == null ? null : data.getDataSource().getDefaultContext();
    }
    @Override public DBSDataContainer getDataContainer() { return data; }
    @Override public ResultSetViewer getResultSetController() { return viewer; }
    @Override public boolean isReadyToRun() { return false; }
    @Override
    public void openNewContainer(DBRProgressMonitor monitor, DBSDataContainer container, DBDDataFilter filter) {}

    @Override
    public IResultSetDecorator createResultSetDecorator() {
        return new ResultSetDecoratorBase() {
            @Override public long getDecoratorFeatures() { return FEATURE_NONE; }
            @Override public String getPreferredPresentation() { return "spreadsheet"; }
            @Override public String getEmptyDataMessage() { return "No IQL result."; }
            @Override public String getEmptyDataDescription() { return ""; }
            @Override public Boolean getAutoRecordMode() { return false; }
        };
    }
}
