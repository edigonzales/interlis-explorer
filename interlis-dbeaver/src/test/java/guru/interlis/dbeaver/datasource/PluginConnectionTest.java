package guru.interlis.dbeaver.datasource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.osgi.framework.Bundle;
import org.osgi.framework.Constants;
import org.osgi.framework.FrameworkUtil;
import org.osgi.framework.launch.Framework;
import org.osgi.framework.launch.FrameworkFactory;
import org.osgi.framework.namespace.PackageNamespace;
import org.osgi.framework.wiring.BundleWiring;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.ServiceLoader;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
class PluginConnectionTest {
    private static final Path FIXTURES = Path.of(System.getProperty("fixtures.dir"));
    private static final Path A = FIXTURES.resolve("ili24/relations-demo.xtf");
    private static final Path A_MODEL = A.resolveSibling("RelationsDemo.ili");
    private static final Path B = FIXTURES.resolve("ili24/structures-and-link.xtf");
    private static final Path B_MODEL = B.resolveSibling("Reference24.ili");
    private static final Path TEMP = Path.of(System.getProperty("java.io.tmpdir"));
    private static final String PACKAGE = "guru.interlis.dbeaver.datasource.";
    private static Framework framework;
    private static Bundle explorer;
    private static Class<?> configurationType;
    private static Class<?> containerType;
    private static Class<?> monitorType;
    private static Class<?> sourceType;
    private static Class<?> settingsType;
    private static Object provider;

    @BeforeAll
    static void startTarget(@TempDir Path storage) throws Exception {
        // DBeaver can have initialized JDBC before the Explorer bundle is loaded.
        DriverManager.getDrivers();
        var factory = ServiceLoader.load(FrameworkFactory.class).findFirst().orElseThrow();
        framework = factory.newFramework(Map.of(Constants.FRAMEWORK_STORAGE, storage.toString()));
        framework.start();
        var context = framework.getBundleContext();
        var home = Path.of(System.getProperty("dbeaver.home"));
        for (var line : Files.readAllLines(home.resolve("configuration/org.eclipse.equinox.simpleconfigurator/bundles.info"))) {
            if (line.isBlank() || line.startsWith("#") || line.startsWith("org.eclipse.osgi,")) continue;
            var entry = line.split(",", 5);
            if (entry[0].equals("guru.interlis.dbeaver")) continue;
            context.installBundle(home.resolve(entry[2]).toUri().toString());
        }
        explorer = context.installBundle(Path.of(System.getProperty("plugin.jar")).toUri().toString());
        explorer.start();
        configurationType = explorer.loadClass("org.jkiss.dbeaver.model.connection.DBPConnectionConfiguration");
        containerType = explorer.loadClass("org.jkiss.dbeaver.model.DBPDataSourceContainer");
        monitorType = explorer.loadClass("org.jkiss.dbeaver.model.runtime.DBRProgressMonitor");
        sourceType = explorer.loadClass(PACKAGE + "InterlisDataSource");
        settingsType = explorer.loadClass(PACKAGE + "ConnectionSettings");
        provider = explorer.loadClass(PACKAGE + "InterlisProvider").getConstructor().newInstance();
    }

    @AfterAll
    static void stopTarget() throws Exception {
        if (framework == null) return;
        framework.stop();
        assertNotEquals(org.osgi.framework.FrameworkEvent.WAIT_TIMEDOUT, framework.waitForStop(10_000).getType());
    }

    @Test
    void importsGsonAndSwtEventsFromTheTarget() throws Exception {
        var wiring = explorer.adapt(BundleWiring.class);
        var packageNamespace = PackageNamespace.PACKAGE_NAMESPACE;
        for (var dependency : Map.of(
                "com.google.gson.Gson", "com.google.gson",
                "org.eclipse.swt.events.ModifyListener", "org.eclipse.swt").entrySet()) {
            var type = explorer.loadClass(dependency.getKey());
            var provider = FrameworkUtil.getBundle(type);
            assertEquals(dependency.getValue(), provider.getSymbolicName());
            assertTrue(wiring.getRequiredWires(packageNamespace).stream().anyMatch(wire ->
                    type.getPackageName().equals(wire.getCapability().getAttributes().get(packageNamespace))
                            && provider.equals(wire.getProviderWiring().getBundle())), type.getPackageName());
        }
        assertNull(explorer.getEntry("previous-compilation-data.bin"));
        assertTrue(Collections.list(explorer.getEntryPaths("lib/")).stream()
                .noneMatch(path -> path.startsWith("lib/gson-")));
    }

    @Test
    void opensARealConnectionWithAnotherDuckDbDriverLoaded(@TempDir Path drivers) throws Exception {
        assertSame(explorer, FrameworkUtil.getBundle(
                explorer.loadClass("guru.interlis.dbeaver.inspector.ObjectInspectorView")));
        var privateDriver = explorer.loadClass("org.duckdb.DuckDBDriver");
        assertSame(explorer, FrameworkUtil.getBundle(privateDriver));
        assertSame(explorer, FrameworkUtil.getBundle(explorer.loadClass("guru.interlis.explorer.host.ExplorerSession")));

        var entry = Collections.list(explorer.getEntryPaths("lib/")).stream()
                .filter(path -> path.startsWith("lib/duckdb_jdbc-")).findFirst().orElseThrow();
        var otherJar = drivers.resolve("duckdb.jar");
        try (var bytes = explorer.getEntry(entry).openStream()) {
            Files.copy(bytes, otherJar);
        }
        // Model a DBeaver connection whose driver and native library are already loaded separately.
        try (var loader = new URLClassLoader(new URL[]{otherJar.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            var otherDriver = loader.loadClass(privateDriver.getName()).asSubclass(Driver.class);
            assertNotSame(privateDriver, otherDriver);
            try (var connection = otherDriver.getConstructor().newInstance().connect("jdbc:duckdb:", null)) {
                assertFalse(connection.isClosed());
                var before = storeDirectories();
                var source = open(connection(A, A_MODEL.toString(), "", ""), monitor());
                try {
                    var topic = child(model(source, "RelationsDemo"), "Data");
                    assertEquals(List.of("Parent (1)", "Item (2)", "Link", "Review"),
                            values(children(topic), "getOverloadedName"));
                    assertEquals(List.of("title", "details"), values(children(child(topic, "Item")), "getName"));
                    assertEquals(List.of("subject", "reviewer", "remark"),
                            values(children(child(topic, "Review")), "getName"));
                } finally {
                    shutdown(source);
                }
                assertEquals(before, storeDirectories());
            }
        }
    }

    @Test
    void detectsModelsLocallyAndAlwaysKeepsThePublicRepositoryLast() throws Exception {
        var read = settingsType.getDeclaredMethod("read", configurationType);
        var locations = settingsType.getDeclaredMethod("modelSources");
        var save = settingsType.getDeclaredMethod("save", configurationType);
        read.setAccessible(true);
        locations.setAccessible(true);
        save.setAccessible(true);
        var property = configurationType.getMethod("getProviderProperty", String.class);

        var fresh = read.invoke(null, configurationType.getConstructor().newInstance());
        assertEquals("", locations.invoke(fresh));
        var connection = connection(A, "", "", "");
        var set = configurationType.getMethod("setProviderProperty", String.class, String.class);
        set.invoke(connection.configuration(), "interlis.publicRepository", "false");
        set.invoke(connection.configuration(), "interlis.modelSources", "https://models.interlis.ch/\nextra-models");
        var current = read.invoke(null, connection.configuration());
        save.invoke(current, connection.configuration());
        assertNull(property.invoke(connection.configuration(), "interlis.publicRepository"));
        assertNull(property.invoke(connection.configuration(), "interlis.modelDirectories"));
        var configMethod = settingsType.getDeclaredMethod("repositoryConfig", Path.class);
        configMethod.setAccessible(true);
        var config = configMethod.invoke(read.invoke(null, connection.configuration()), A.getParent());
        var ordered = (List<?>) config.getClass().getMethod("sources").invoke(config);
        var uris = new java.util.ArrayList<String>();
        for (var entry : ordered) {
            var base = entry.getClass().getMethod("base").invoke(entry);
            uris.add(base.getClass().getMethod("uri").invoke(base).toString());
        }
        assertEquals(List.of(A.getParent().toUri().toString(),
                A.getParent().resolve("extra-models").toUri().toString(), "https://models.interlis.ch/"), uris);
        var source = open(connection, monitor());
        try {
            assertNotNull(child(child(model(source, "RelationsDemo"), "Data"), "Item"));
        } finally {
            shutdown(source);
        }
    }

    @Test
    void migratesOldSearchLocationsWithoutLosingFilesOrDirectoryOrder() throws Exception {
        var config = configurationType.getConstructor().newInstance();
        var set = configurationType.getMethod("setProviderProperty", String.class, String.class);
        set.invoke(config, "interlis.modelFiles", "local.ili");
        set.invoke(config, "interlis.modelDirectories", "first\nsecond");
        set.invoke(config, "interlis.repositories", "https://example.invalid/models");
        var read = settingsType.getDeclaredMethod("read", configurationType);
        var save = settingsType.getDeclaredMethod("save", configurationType);
        read.setAccessible(true);
        save.setAccessible(true);
        save.invoke(read.invoke(null, config), config);
        var property = configurationType.getMethod("getProviderProperty", String.class);
        assertEquals("first\nsecond\nhttps://example.invalid/models/", property.invoke(config, "interlis.modelSources"));
        assertEquals("local.ili", property.invoke(config, "interlis.modelFiles"));
        assertNull(property.invoke(config, "interlis.repositories"));
    }

    @Test
    void headerCheckReadsModelNamesWithoutImportingTheBody(@TempDir Path input) throws Exception {
        var before = storeDirectories();
        var truncated = Files.writeString(input.resolve("header-only.xtf"),
                Files.readString(A).substring(0, Files.readString(A).indexOf("<i:datasection")));
        var tokenType = explorer.loadClass("guru.interlis.execution.CancellationToken");
        var token = tokenType.getMethod("none").invoke(null);
        var check = explorer.loadClass(PACKAGE + "InterlisConnectionPage")
                .getDeclaredMethod("inspectHeader", Path.class, tokenType);
        check.setAccessible(true);
        var header = check.invoke(null, truncated, token);
        assertEquals(Map.of("RelationsDemo", Optional.empty()), header.getClass().getMethod("models").invoke(header));
        var invalid = Files.writeString(input.resolve("invalid.xtf"), "<not-xtf/>");
        assertThrows(InvocationTargetException.class, () -> check.invoke(null, invalid, token));
        assertEquals(before, storeDirectories());
        assertNotNull(explorer.getEntry("icons/interlis-database-large.svg"));
    }

    @Test
    void retainsEachConfigurationAndReconnectsToANewStoreWithoutAffectingTheOtherConnection() throws Exception {
        var before = storeDirectories();
        var first = connection(A, A_MODEL.getFileName().toString(), "", "https://example.invalid/model-index");
        var second = connection(B, B_MODEL.getFileName().toString(), "", "");
        assertEquals("https://example.invalid/model-index",
                configurationType.getMethod("getProviderProperty", String.class)
                         .invoke(first.configuration(), "interlis.modelSources"));
        assertEquals("", configurationType.getMethod("getProviderProperty", String.class)
                .invoke(second.configuration(), "interlis.modelSources"));
        var sourceA = open(first, monitor());
        try {
            var oldTopic = child(model(sourceA, "RelationsDemo"), "Data");
            var oldStore = onlyNewStore(before);
            var sourceB = open(second, monitor());
            try {
                assertSame(sourceA, current(first));
                assertSame(sourceB, current(second));
                assertNotNull(model(sourceB, "Reference24"));
                shutdown(sourceA);
                assertNull(current(first));
                assertFalse(Files.exists(oldStore));
                assertTrue(children(oldTopic).isEmpty());
                assertNotNull(model(sourceB, "Reference24"));
                assertEquals(1, storeDirectories().size() - before.size());
                var reconnectBaseline = storeDirectories();
                var newSourceA = open(first, monitor());
                try {
                    assertSame(newSourceA, current(first));
                    assertNotSame(sourceA, newSourceA);
                    assertNotEquals(oldStore, onlyNewStore(reconnectBaseline));
                    assertNotNull(model(newSourceA, "RelationsDemo"));
                } finally {
                    shutdown(newSourceA);
                }
            } finally {
                shutdown(sourceB);
            }
        } finally {
            shutdown(sourceA);
        }
        assertEquals(before, storeDirectories());
    }

    @Test
    void importsXtf23WithOnlyAnOfflineModelDirectory() throws Exception {
        var delivery = FIXTURES.resolve("ili23/identity.xtf");
        var source = open(connection(delivery, "", ".", ""), monitor());
        try {
            var topic = child(model(source, "Reference23"), "Records");
            var item = child(topic, "Item");
            assertEquals("Item (2)", item.getClass().getMethod("getOverloadedName").invoke(item));
            assertEquals(List.of("code", "details"), values(children(item), "getName"));
        } finally {
            shutdown(source);
        }
    }

    @Test
    void distinguishesMissingInputInvalidModelImportFailureAndCancellation(@TempDir Path input) throws Exception {
        var before = storeDirectories();
        var absent = connection(A, input.resolve("absent.ili").toString(), "", "");
        assertOpenFailure(absent, monitor(), "Cannot access INTERLIS input", "absent.ili");
        var invalidModel = Files.writeString(input.resolve("invalid.ili"),
                Files.readString(A_MODEL).replace("title : TEXT;", "title : UndefinedType;"));
        assertOpenFailure(connection(A, invalidModel.toString(), "", ""), monitor(), "Cannot prepare INTERLIS models", "");
        var broken = input.resolve("truncated.xtf");
        Files.writeString(broken, Files.readString(A).replace("</i:transfer>", ""));
        assertOpenFailure(connection(broken, A_MODEL.toString(), "", ""), monitor(), "Cannot import", "");
        var cancelled = new AtomicBoolean();
        var cancellingMonitor = monitor(cancelled, task -> {
            if (task.equals("Read INTERLIS navigator metadata")) cancelled.set(true);
        });
        assertOpenFailure(connection(A, A_MODEL.toString(), "", ""), cancellingMonitor, "cancelled", "");
        assertEquals(before, storeDirectories());
    }

    @Test
    void shuttingDownDuringOpenDiscardsEvenAFullyImportedDelivery() throws Exception {
        var before = storeDirectories();
        var connection = connection(A, A_MODEL.toString(), "", "");
        var constructor = sourceType.getDeclaredConstructor(containerType);
        constructor.setAccessible(true);
        var opening = constructor.newInstance(connection.container());
        var settings = settingsType.getDeclaredMethod("read", configurationType);
        settings.setAccessible(true);
        var open = sourceType.getDeclaredMethod("open", settingsType, monitorType);
        open.setAccessible(true);
        var imported = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var monitor = monitor(new AtomicBoolean(), task -> {
            if (task.equals("Read INTERLIS navigator metadata")) {
                imported.countDown();
                await(release);
            }
        });
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var result = workers.submit(() -> open.invoke(opening, settings.invoke(null, connection.configuration()), monitor));
            try {
                await(imported);
                onlyNewStore(before);
                assertTrue(values(models(opening), "getName").isEmpty());
                var disconnected = workers.submit(() -> {
                    shutdown(opening);
                    return null;
                });
                awaitClosed(opening);
                assertFalse(disconnected.isDone(), "The opening worker still owns the store");
                release.countDown();
                var failure = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
                assertTrue(failure.getCause().getCause().getMessage().contains("cancelled"));
                disconnected.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
        assertTrue(models(opening).isEmpty());
        assertEquals(before, storeDirectories());
    }

    @Test
    void disconnectWaitsForTheStoreBorrowerAndDiscardsItsResult() throws Exception {
        var before = storeDirectories();
        var connection = connection(A, A_MODEL.toString(), "", "");
        var source = open(connection, monitor());
        var workType = explorer.loadClass(PACKAGE + "InterlisDataSource$SessionWork");
        var access = sourceType.getMethod("withSession", monitorType, workType);
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var work = Proxy.newProxyInstance(workType.getClassLoader(), new Class<?>[]{workType},
                (object, method, args) -> {
                    var session = args[0];
                    var directory = (Path) session.getClass().getMethod("directory").invoke(session);
                    running.countDown();
                    await(release);
                    assertTrue(Files.isDirectory(directory), "Store must still exist while borrowed");
                    return "late result";
                });
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var result = workers.submit(() -> access.invoke(source, monitor(), work));
            try {
                await(running);
                var disconnected = workers.submit(() -> {
                    shutdown(source);
                    return null;
                });
                awaitClosed(source);
                assertNull(current(connection));
                assertFalse(disconnected.isDone(), "The borrower still owns the store");
                release.countDown();
                var failure = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
                assertEquals("guru.interlis.execution.OperationCancelledException",
                        failure.getCause().getCause().getClass().getName());
                disconnected.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        } finally {
            shutdown(source);
        }
        assertEquals(before, storeDirectories());
    }

    @Test
    void iqlProposalsReplaceTheCoreRangeAndRejectStaleEditorState() throws Exception {
        var first = connection(A, A_MODEL.toString(), "", "");
        var second = connection(B, B_MODEL.toString(), "", "");
        var sourceA = open(first, monitor());
        try {
            var sourceB = open(second, monitor());
            try {
                var item = child(child(model(sourceA, "RelationsDemo"), "Data"), "Item");
                assertEquals("RelationsDemo.Data.Item", item.getClass().getMethod("queryClass").invoke(item).toString());
                var editor = new EditorCompletion();
                String prefix = "SELECT TID(i) AS id, i->";
                String suffix = "\nFROM Item i\nORDER BY i->title";
                editor.source = sourceA;
                editor.edit(prefix + suffix, prefix.length());
                assertTrue(editor.labels().containsAll(List.of("title", "details")));
                editor.apply(editor.proposal("title"));
                assertEquals(prefix + "title" + suffix, editor.text());
                assertEquals(1, editor.applied);

                editor.edit(prefix + "tixle" + suffix, prefix.length() + 2);
                editor.apply(editor.proposal("title"));
                assertEquals(prefix + "title" + suffix, editor.text(), "Replace the suffix after the caret too");
                String nested = "SELECT i->details->";
                editor.edit(nested + "ow FROM Item i", nested.length() + 2);
                editor.apply(editor.proposal("owner"));
                assertEquals(nested + "owner FROM Item i", editor.text());

                editor.edit(prefix + suffix, prefix.length());
                var old = editor.proposal("title");
                editor.caret++;
                assertTrue(editor.proposalsAt(prefix.length()).isEmpty(), "Discard a response for an old caret");
                editor.apply(old);
                assertEquals(prefix + suffix, editor.text(), "Moved caret");
                editor.edit(prefix + suffix + " ", prefix.length());
                editor.edit(prefix + suffix, prefix.length());
                editor.apply(old);
                assertEquals(prefix + suffix, editor.text(), "Changed revision despite identical text");

                old = editor.proposal("title");
                editor.source = sourceB;
                editor.apply(old);
                assertEquals(prefix + suffix, editor.text(), "Changed session");
                assertTrue(editor.labels().contains("count"));
                assertFalse(editor.labels().contains("title"));
                editor.source = sourceA;
                old = editor.proposal("title");
                shutdown(sourceA);
                editor.source = current(first);
                editor.apply(old);
                assertEquals(prefix + suffix, editor.text(), "Disconnected session");
                assertTrue(editor.labels().isEmpty());
                assertEquals(3, editor.applied, "Only applied proposals notify the editor");
                editor.edit("SEL", 3);
                assertEquals(List.of("SELECT"), editor.labels(), "Syntax suggestions while disconnected");
                editor.apply(editor.proposal("SELECT"));
                assertEquals("SELECT", editor.text());
            } finally {
                shutdown(sourceB);
            }
        } finally {
            shutdown(sourceA);
        }
    }

    @Test
    void iqlPreviewFeedsTypedRowsAndSeparateOccurrencesToDBeaver() throws Exception {
        var source = open(connection(A, A_MODEL.toString(), "", ""), monitor());
        try {
            var result = query(source, """
                    SELECT INTERLIS.len(i->title) AS n, n / 0 AS quotient, i->title
                    FROM Item i ORDER BY i->title
                    """, monitor());
            var selected = new ArrayList<Object>();
            var rows = readResult(result, selected);
            assertEquals(2, rows.size());
            String title = "Item with an unresolved reference";
            assertEquals(Arrays.asList(BigDecimal.valueOf(title.length()), null, title),
                    Arrays.asList(rows.getFirst()).subList(0, 3));
            assertSame(source, property(selected.getFirst(), "session"));
            assertEquals("i2", objectAtSelectedPosition(source, selected.getFirst()));
            assertEquals("i1", objectAtSelectedPosition(source, selected.getLast()));
            var selection = selected.getFirst();
            var rowOccurrence = ((Optional<?>) property(selection, "occurrence")).orElseThrow();
            assertEquals("", property(rowOccurrence, "valuePath"));
            var cells = (List<?>) property(selection, "cells");
            assertEquals("NULL", property(cells.get(1), "state").toString());
            assertEquals(Optional.empty(), property(cells.get(1), "occurrence"));
            var titleOccurrence = ((Optional<?>) property(cells.get(2), "occurrence")).orElseThrow();
            assertEquals(property(rowOccurrence, "sourcePosition"), property(titleOccurrence, "sourcePosition"));
            assertEquals("/RelationsDemo.Data.Item.title", property(titleOccurrence, "valuePath"));

            selected.clear();
            var equal = readResult(query(source,
                    "SELECT INTERLIS.len(title) - INTERLIS.len(title) AS n FROM Item", monitor()), selected);
            assertEquals(equal.getFirst()[0], equal.getLast()[0]);
            assertEquals(List.of("i1", "i2"), List.of(objectAtSelectedPosition(source, selected.getFirst()),
                    objectAtSelectedPosition(source, selected.getLast())));

            selected.clear();
            var duplicate = ((List<?>) property(result, "rows")).getFirst();
            var repeated = result.getClass().getConstructor(sourceType, List.class, List.class, boolean.class)
                    .newInstance(source, property(result, "columns"), List.of(duplicate, duplicate), false);
            readResult(repeated, selected);
            assertEquals(property(selected.getFirst(), "occurrence"), property(selected.getLast(), "occurrence"));
            assertEquals(property(selected.getFirst(), "cells"), property(selected.getLast(), "cells"));
            assertNotEquals(selected.getFirst(), selected.getLast(),
                    "Selecting a different native row must reset navigation even for identical rows");

            selected.clear();
            var aggregate = readResult(query(source, "SELECT COUNT(*) AS n FROM Item", monitor()), selected);
            assertEquals(new BigDecimal("2"), aggregate.getFirst()[0]);
            assertEquals(Optional.empty(), property(selected.getFirst(), "occurrence"));
        } finally {
            shutdown(source);
        }
    }

    @Test
    void previewDisplaysMissingValuesAsNullWithoutLosingTheirTransferState() throws Exception {
        var source = open(connection(B.resolveSibling("geometry.xtf"), B_MODEL.toString(), "", ""), monitor());
        try {
            var result = query(source, """
                    SELECT INTERLIS.len(i->required) AS n, n / 0 AS quotient, i->count, i->trace, i->points,
                           INTERLIS.trim("%s") AS longText
                    FROM Item i
                    """.formatted("visible" + "x".repeat(2048) + "hidden tail"), monitor());
            var selected = new ArrayList<Object>();
            var bindings = new ArrayList<Object>();
            var row = readResult(result, selected, bindings).getFirst();
            var cells = (List<?>) property(selected.getFirst(), "cells");
            assertNull(row[1]);
            assertNull(row[2], "Missing values use the native DBeaver null rendering");
            assertNull(property(cells.get(2), "value"));
            assertEquals("NULL", property(cells.get(1), "state").toString());
            assertEquals("MISSING", property(cells.get(2), "state").toString());
            assertNull(property(cells.get(3), "value"));
            assertInstanceOf(byte[].class, row[4]);

            var inspected = inspect(inspectionRequest(source, occurrence(selected.getFirst())));
            var missing = entry((List<?>) property(inspected, "roots"), "count");
            var plan = property(inspected, "plan");
            var labels = explorer.loadClass("guru.interlis.dbeaver.inspector.InspectorLabels");
            var valueLabel = labels.getDeclaredMethod("value", missing.getClass(), plan.getClass());
            valueLabel.setAccessible(true);
            assertEquals("[NULL]", valueLabel.invoke(null, missing, plan));

            var searchType = explorer.loadClass("org.jkiss.dbeaver.ui.controls.findandreplace.SearchQuickFilterInfo");
            var search = searchType.getConstructor(String.class, boolean.class, boolean.class, boolean.class);
            var formatType = explorer.loadClass("org.jkiss.dbeaver.model.data.DBDDisplayFormat");
            var ui = formatType.getField("UI").get(null);
            var adapter = explorer.loadClass("guru.interlis.dbeaver.result.IqlResultData");
            var matches = adapter.getDeclaredMethod("matches", Object[].class, List.class, searchType,
                    formatType, boolean.class);
            matches.setAccessible(true);
            for (var text : List.of("null", "projection error", "explicit radius", "wkb bytes", "visible")) {
                assertEquals(true, matches.invoke(null, row, bindings,
                        search.newInstance(text, false, false, false), ui, false), text);
            }
            for (var text : List.of("missing", "hidden tail", "[B@", "INTERLIS row identity")) {
                assertEquals(false, matches.invoke(null, row, bindings,
                        search.newInstance(text, false, false, false), ui, false), text);
            }
            assertEquals(false, matches.invoke(null, row, List.of(bindings.get(1)),
                    search.newInstance("projection error", false, false, false), ui, false));
            assertEquals(true, matches.invoke(null, row, List.of(bindings.get(2)),
                    search.newInstance("null", false, false, false), ui, false));
        } finally {
            shutdown(source);
        }
    }

    @Test
    void selectedIqlReportsDocumentOffsetsAndCancelledPreviewCanRunAgain() throws Exception {
        var source = open(connection(A, A_MODEL.toString(), "", ""), monitor());
        try {
            String prefix = "// 😀 preceding text\n";
            String invalid = "SELECT i->nonexistent FROM Item i";
            var inputType = explorer.loadClass("guru.interlis.dbeaver.editor.IqlQueryText");
            var from = inputType.getDeclaredMethod("from", String.class, int.class, int.class);
            from.setAccessible(true);
            var input = from.invoke(null, prefix + invalid + "\nignored", prefix.length(), invalid.length());
            var failure = assertThrows(InvocationTargetException.class,
                    () -> query(source, (String) property(input, "text"), monitor())).getCause();
            assertEquals("BINDING", property(failure, "code").toString());
            assertTrue(failure.getMessage().contains("nonexistent"), failure::getMessage);
            var start = inputType.getDeclaredMethod("documentStart", failure.getClass());
            var end = inputType.getDeclaredMethod("documentEnd", failure.getClass());
            start.setAccessible(true);
            end.setAccessible(true);
            var document = prefix + invalid;
            assertEquals("nonexistent", document.substring((int) start.invoke(input, failure),
                    (int) end.invoke(input, failure)));

            var cancelled = new AtomicBoolean();
            var cancellingMonitor = monitor(cancelled, task -> {
                if (task.equals("Read IQL preview")) cancelled.set(true);
            });
            String query = "SELECT TID(i) AS id, i->title FROM Item i ORDER BY i->title";
            var cancellation = assertThrows(InvocationTargetException.class,
                    () -> query(source, query, cancellingMonitor)).getCause();
            assertEquals("guru.interlis.execution.OperationCancelledException", cancellation.getClass().getName());
            var recovered = query(source, query, monitor());
            assertEquals(2, ((List<?>) property(recovered, "rows")).size());
        } finally {
            shutdown(source);
        }
    }

    private static Object query(Object source, String text, Object monitor) throws ReflectiveOperationException {
        return explorer.loadClass("guru.interlis.dbeaver.result.IqlResult")
                .getMethod("execute", sourceType, String.class, monitorType).invoke(null, source, text, monitor);
    }

    @Test
    void inspectionRevealsTheExactListOccurrenceAndLeavesUnknownPathsUnselected() throws Exception {
        var source = open(connection(B, B_MODEL.toString(), "", ""), monitor());
        try {
            var result = query(source, "SELECT d->label FROM Item i EXPAND i->details AS d", monitor());
            var rows = (List<?>) property(result, "rows");
            var first = inspect(inspectionRequest(source, occurrence(rows.getFirst())));
            var secondOccurrence = occurrence(rows.getLast());
            var second = inspect(inspectionRequest(source, secondOccurrence));
            assertEquals("i1", inspectedTid(first));
            assertEquals("i1", inspectedTid(second));
            assertEquals(List.of("required", "details", "count", "points", "trace", "traces", "shape", "shapes", "Link"),
                    values((List<?>) property(second, "roots"), "label"));
            var firstPath = (List<?>) property(first, "reveal");
            var secondPath = (List<?>) property(second, "reveal");
            assertEquals(List.of("details", "1"), values(firstPath, "label"));
            assertEquals(List.of("details", "2"), values(secondPath, "label"));
            assertEquals(Optional.of(secondOccurrence), property(secondPath.getLast(), "occurrence"));

            var missing = secondOccurrence.getClass().getConstructor(long.class, String.class)
                    .newInstance(property(secondOccurrence, "sourcePosition"), "/missing");
            var fallback = inspect(inspectionRequest(source, missing));
            assertEquals("i1", inspectedTid(fallback));
            assertEquals(List.of(), property(fallback, "reveal"));
        } finally {
            shutdown(source);
        }
    }

    @Test
    void followsNestedReferencesAndBothAssociationRolesWithIndependentVisits() throws Exception {
        var source = open(connection(A, A_MODEL.toString(), "", ""), monitor());
        try {
            var history = new History();
            var root = history.start(inspectionRequest(source, itemOccurrences(source).getLast()));
            var empty = history.state(List.of(), null);
            var item = inspect(property(root, "request"));
            assertEquals("i1", inspectedTid(item));
            assertTrue(history.finish(root, true, empty));
            var details = entry((List<?>) property(item, "roots"), "details");
            var owner = entry((List<?>) property(details, "children"), "owner");
            var itemState = history.state(List.of(property(details, "path")), (String) property(owner, "path"));
            var toParent = history.follow(target(owner));
            var parent = inspect(property(toParent, "request"));
            assertEquals("p1", inspectedTid(parent));
            var roots = (List<?>) property(parent, "roots");
            assertEquals("Parent", property(((Optional<?>) property(entry(roots, "title"), "value")).orElseThrow(), "value"));
            assertTrue(history.finish(toParent, true, itemState));

            var link = entry(roots, "Link");
            var review = entry(roots, "Review");
            var linkMembers = (List<?>) property(link, "children");
            var reviewMembers = (List<?>) property(review, "children");
            assertEquals(List.of("parent", "items", "note"), values(linkMembers, "label"));
            assertEquals(List.of("subject", "reviewer", "remark"), values(reviewMembers, "label"));
            assertEquals("linked", property(((Optional<?>) property(linkMembers.getLast(), "value")).orElseThrow(), "value"));
            assertEquals("reviewed", property(((Optional<?>) property(reviewMembers.getLast(), "value")).orElseThrow(), "value"));
            assertEquals(target(owner), target(linkMembers.getFirst()));
            assertEquals(target(owner), target(reviewMembers.get(1)));
            var parentState = history.state(List.of(property(link, "path"), property(review, "path")),
                    (String) property(linkMembers.get(1), "path"));

            var cycle = history.follow(target(linkMembers.get(1)));
            assertEquals("i1", inspectedTid(inspect(property(cycle, "request"))));
            assertEquals(empty, property(cycle, "restore"), "A new visit to the same object starts collapsed");
            assertTrue(history.finish(cycle, true, parentState));
            var backToParent = history.go("BACK");
            assertEquals("p1", inspectedTid(inspect(property(backToParent, "request"))));
            assertEquals(parentState, property(backToParent, "restore"));
            assertTrue(history.finish(backToParent, true, empty));
            var backToItem = history.go("BACK");
            var reloadedItem = inspect(property(backToItem, "request"));
            assertEquals("i1", inspectedTid(reloadedItem));
            assertEquals(itemState, property(backToItem, "restore"));
            var path = reloadedItem.getClass().getDeclaredMethod("pathTo", String.class);
            path.setAccessible(true);
            assertEquals(List.of("details", "owner"),
                    values((List<?>) path.invoke(reloadedItem, property(itemState, "selection")), "label"));
            assertTrue(history.finish(backToItem, true, parentState));

            var forward = history.go("FORWARD");
            assertEquals(parentState, property(forward, "restore"));
            assertTrue(history.finish(forward, true, itemState));
            assertTrue(history.canGo("FORWARD"));
            var viaReview = history.follow(target(reviewMembers.getFirst()));
            assertEquals("i1", inspectedTid(inspect(property(viaReview, "request"))));
            assertTrue(history.finish(viaReview, true, parentState));
            assertFalse(history.canGo("FORWARD"));

            var unresolved = inspect(inspectionRequest(source, itemOccurrences(source).getFirst()));
            var unresolvedDetails = entry((List<?>) property(unresolved, "roots"), "details");
            var unresolvedOwner = entry((List<?>) property(unresolvedDetails, "children"), "owner");
            assertEquals(OptionalLong.empty(), property(unresolvedOwner, "targetPosition"));
            var reference = ((Optional<?>) property(unresolvedOwner, "value")).orElseThrow();
            assertEquals("p404", property(property(reference, "target"), "value"));
        } finally {
            shutdown(source);
        }
    }

    @Test
    void unsuccessfulNavigationKeepsTheActiveVisitAndForwardBranch() throws Exception {
        var source = open(connection(A, A_MODEL.toString(), "", ""), monitor());
        try {
            var history = new History();
            var empty = history.state(List.of(), null);
            var items = itemOccurrences(source);
            var first = history.start(inspectionRequest(source, items.getLast()));
            assertTrue(history.finish(first, true, empty));
            var next = history.follow((long) property(items.getFirst(), "sourcePosition"));
            assertTrue(history.finish(next, true, empty));
            assertTrue(history.finish(history.go("BACK"), true, empty));

            var missing = history.follow(Long.MAX_VALUE);
            assertEquals(Optional.empty(), loadInspection(property(missing, "request")));
            assertFalse(history.finish(missing, false, empty));
            assertFalse(history.canGo("BACK"));
            assertTrue(history.canGo("FORWARD"));
            var cancelled = history.go("FORWARD");
            assertFalse(history.finish(cancelled, false, empty));
            assertTrue(history.canGo("FORWARD"));
            var retry = history.go("FORWARD");
            assertEquals("i2", inspectedTid(inspect(property(retry, "request"))));
            assertTrue(history.finish(retry, true, empty));
            assertEquals("i1", inspectedTid(inspect(property(history.go("BACK"), "request"))));
        } finally {
            shutdown(source);
        }
    }

    @Test
    void selectionChangesAndDisconnectDiscardHistoryAndLateNavigation() throws Exception {
        var delivery = connection(A, A_MODEL.toString(), "", "");
        var source = open(delivery, monitor());
        var other = open(connection(B, B_MODEL.toString(), "", ""), monitor());
        try {
            var history = new History();
            var empty = history.state(List.of(), null);
            var i1 = itemOccurrences(source).getLast();
            var request = inspectionRequest(source, i1);
            var slow = history.start(request);
            assertEquals("i1", inspectedTid(inspect(property(slow, "request"))));
            var current = history.start(request);
            assertFalse(history.finish(slow, true, empty), "Reselecting the same row discards the earlier reply");
            assertTrue(history.finish(current, true, empty));

            var jump = history.follow((long) property(i1, "sourcePosition"));
            assertTrue(history.finish(jump, true, empty));
            assertTrue(history.canGo("BACK"));
            var pendingBack = history.go("BACK");
            var otherRows = (List<?>) property(query(other, "SELECT TID(i) FROM Item i", monitor()), "rows");
            var switched = history.start(inspectionRequest(other, occurrence(otherRows.getFirst())));
            assertFalse(history.finish(pendingBack, true, empty));
            assertTrue(history.finish(switched, true, empty));
            assertFalse(history.canGo("BACK"));
            assertFalse(history.canGo("FORWARD"));

            var disconnecting = history.start(request);
            shutdown(source);
            assertFalse(history.finish(disconnecting, true, empty), "Disconnect invalidates even the latest reply");
            assertNull(history.follow((long) property(i1, "sourcePosition")));
            var clearing = history.start(inspectionRequest(other, occurrence(otherRows.getFirst())));
            history.clear();
            assertFalse(history.finish(clearing, true, empty));
        } finally {
            shutdown(source);
            shutdown(other);
        }
    }

    private static List<Object> itemOccurrences(Object source) throws ReflectiveOperationException {
        var result = query(source, "SELECT TID(i) FROM Item i ORDER BY i->title", monitor());
        var rows = (List<?>) property(result, "rows");
        return List.of(occurrence(rows.getFirst()), occurrence(rows.getLast()));
    }

    private static Object entry(List<?> entries, String label) throws ReflectiveOperationException {
        for (var entry : entries) if (label.equals(property(entry, "label"))) return entry;
        throw new AssertionError("Missing inspector entry: " + label);
    }

    private static long target(Object entry) throws ReflectiveOperationException {
        return ((OptionalLong) property(entry, "targetPosition")).orElseThrow();
    }

    private static Object occurrence(Object row) throws ReflectiveOperationException {
        return ((Optional<?>) property(row, "occurrence")).orElseThrow();
    }

    private static Object inspectionRequest(Object source, Object occurrence) throws ReflectiveOperationException {
        var request = explorer.loadClass("guru.interlis.dbeaver.inspector.InspectionRequest");
        var constructor = request.getDeclaredConstructor(sourceType, occurrence.getClass());
        constructor.setAccessible(true);
        return constructor.newInstance(source, occurrence);
    }

    private static Object inspect(Object request) throws ReflectiveOperationException {
        return loadInspection(request).orElseThrow();
    }

    private static Optional<?> loadInspection(Object request) throws ReflectiveOperationException {
        var load = request.getClass().getDeclaredMethod("load", monitorType);
        load.setAccessible(true);
        return (Optional<?>) load.invoke(request, monitor());
    }

    private static final class History {
        private final Class<?> type = explorer.loadClass("guru.interlis.dbeaver.inspector.InspectionHistory");
        private final Class<?> load = explorer.loadClass(type.getName() + "$Load");
        private final Class<?> move = explorer.loadClass(type.getName() + "$Move");
        private final Class<?> viewState = explorer.loadClass(type.getName() + "$ViewState");
        private final Object history;

        History() throws ReflectiveOperationException {
            var constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            history = constructor.newInstance();
        }

        Object state(List<?> expanded, String selection) throws ReflectiveOperationException {
            var constructor = viewState.getDeclaredConstructor(List.class, String.class);
            constructor.setAccessible(true);
            return constructor.newInstance(expanded, selection);
        }

        Object start(Object request) throws ReflectiveOperationException {
            return call("start", new Class<?>[]{request.getClass()}, request);
        }

        Object follow(long position) throws ReflectiveOperationException {
            return call("follow", new Class<?>[]{long.class}, position);
        }

        Object go(String direction) throws ReflectiveOperationException {
            return call("go", new Class<?>[]{move}, direction(direction));
        }

        boolean canGo(String direction) throws ReflectiveOperationException {
            return (boolean) call("canGo", new Class<?>[]{move}, direction(direction));
        }

        boolean finish(Object pending, boolean loaded, Object state) throws ReflectiveOperationException {
            return (boolean) call("finish", new Class<?>[]{load, boolean.class, viewState}, pending, loaded, state);
        }

        void clear() throws ReflectiveOperationException {
            call("clear", new Class<?>[0]);
        }

        private Object call(String name, Class<?>[] types, Object... arguments) throws ReflectiveOperationException {
            var method = type.getDeclaredMethod(name, types);
            method.setAccessible(true);
            return method.invoke(history, arguments);
        }

        private Object direction(String name) {
            return Arrays.stream(move.getEnumConstants()).filter(value -> value.toString().equals(name))
                    .findFirst().orElseThrow();
        }
    }

    private static String inspectedTid(Object result) throws ReflectiveOperationException {
        var identity = property(property(property(result, "object"), "object"), "identity");
        return (String) property(((Optional<?>) property(identity, "tid")).orElseThrow(), "value");
    }

    private static List<Object[]> readResult(Object result, List<Object> selections) throws Exception {
        return readResult(result, selections, null);
    }

    private static List<Object[]> readResult(Object result, List<Object> selections, List<Object> bindings)
            throws Exception {
        var adapter = explorer.loadClass("guru.interlis.dbeaver.result.IqlResultData");
        var constructor = adapter.getDeclaredConstructor(result.getClass());
        constructor.setAccessible(true);
        var container = constructor.newInstance(result);
        var selection = adapter.getDeclaredMethod("selection", Object[].class);
        selection.setAccessible(true);
        var source = property(result, "session");
        var noProgress = monitor();
        var sessionType = explorer.loadClass("org.jkiss.dbeaver.model.exec.DBCSession");
        var session = Proxy.newProxyInstance(sessionType.getClassLoader(), new Class<?>[]{sessionType},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getProgressMonitor" -> noProgress;
                    case "getDataSource" -> source;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        var receiverType = explorer.loadClass("org.jkiss.dbeaver.model.data.DBDDataReceiver");
        var resultSetType = explorer.loadClass("org.jkiss.dbeaver.model.exec.DBCResultSet");
        var metadataType = explorer.loadClass("org.jkiss.dbeaver.model.exec.DBCResultSetMetaData");
        var value = resultSetType.getMethod("getAttributeValue", int.class);
        var rows = new ArrayList<Object[]>();
        int columns = ((List<?>) property(result, "columns")).size();
        var receiver = Proxy.newProxyInstance(receiverType.getClassLoader(), new Class<?>[]{receiverType},
                (proxy, method, args) -> {
                    if (method.getName().equals("fetchStart")) {
                        var meta = resultSetType.getMethod("getMeta").invoke(args[1]);
                        var attributes = (List<?>) metadataType.getMethod("getAttributes").invoke(meta);
                        assertEquals(columns + 1, attributes.size());
                        assertEquals("n", property(attributes.getFirst(), "getLabel"));
                         assertEquals("NUMERIC", property(attributes.getFirst(), "getDataKind").toString());
                         assertEquals(java.sql.Types.DECIMAL, property(attributes.getFirst(), "getTypeID"));
                         if (bindings != null) {
                             var bindingType = explorer.loadClass("org.jkiss.dbeaver.model.data.DBDAttributeBinding");
                             var bindingMeta = explorer.loadClass("org.jkiss.dbeaver.model.data.DBDAttributeBindingMeta");
                             var attributeType = explorer.loadClass("org.jkiss.dbeaver.model.exec.DBCAttributeMetaData");
                             var dataSource = explorer.loadClass("org.jkiss.dbeaver.model.DBPDataSource");
                             var handlerProvider = explorer.loadClass("org.jkiss.dbeaver.model.data.DBDValueHandlerProvider");
                             var handler = explorer.loadClass("org.jkiss.dbeaver.model.impl.data.DefaultValueHandler")
                                     .getField("INSTANCE").get(null);
                             // Equinox here has no Workbench value-handler registry.
                             var formatSource = Proxy.newProxyInstance(dataSource.getClassLoader(),
                                     new Class<?>[]{dataSource, handlerProvider}, (p, m, a) -> handler);
                             var formatSession = Proxy.newProxyInstance(sessionType.getClassLoader(),
                                     new Class<?>[]{sessionType}, (p, m, a) -> formatSource);
                             var bindingConstructor = bindingMeta.getConstructor(
                                     explorer.loadClass("org.jkiss.dbeaver.model.struct.DBSDataContainer"),
                                     sessionType, attributeType);
                             for (var attribute : attributes) {
                                 var binding = bindingConstructor.newInstance(null, formatSession, attribute);
                                 if (bindings.size() < columns) {
                                     var configure = attribute.getClass().getDeclaredMethod("configureDisplay", bindingType);
                                     configure.setAccessible(true);
                                     configure.invoke(attribute, binding);
                                 }
                                 bindings.add(binding);
                             }
                         }
                    }
                    if (method.getName().equals("fetchRow")) {
                        var values = new Object[columns + 1];
                        for (int i = 0; i < values.length; i++) values[i] = value.invoke(args[1], i);
                        assertEquals("", values[columns].toString());
                        rows.add(values);
                        selections.add(((Optional<?>) selection.invoke(container, (Object) values)).orElseThrow());
                    }
                    return null;
                });
        explorer.loadClass("org.jkiss.dbeaver.model.struct.DBSDataContainer").getMethod("readData",
                explorer.loadClass("org.jkiss.dbeaver.model.exec.DBCExecutionSource"), sessionType, receiverType,
                explorer.loadClass("org.jkiss.dbeaver.model.data.DBDDataFilter"),
                long.class, long.class, long.class, int.class).invoke(container, null, session, receiver, null, 0, 0, 0, 0);
        return rows;
    }

    private static String objectAtSelectedPosition(Object source, Object selection) throws Exception {
        var occurrence = ((Optional<?>) property(selection, "occurrence")).orElseThrow();
        long position = (long) property(occurrence, "sourcePosition");
        var workType = explorer.loadClass(PACKAGE + "InterlisDataSource$SessionWork");
        var work = Proxy.newProxyInstance(workType.getClassLoader(), new Class<?>[]{workType},
                (proxy, method, args) -> {
                    var store = property(args[0], "store");
                    var found = (Optional<?>) store.getClass().getMethod("objectAt", long.class).invoke(store, position);
                    var object = property(found.orElseThrow(), "object");
                    var tid = (Optional<?>) property(property(object, "identity"), "tid");
                    return property(tid.orElseThrow(), "value");
                });
        return (String) sourceType.getMethod("withSession", monitorType, workType).invoke(source, monitor(), work);
    }

    private static Object property(Object target, String name) throws ReflectiveOperationException {
        var method = target.getClass().getMethod(name);
        method.setAccessible(true);
        return method.invoke(target);
    }

    private static final class EditorCompletion {
        private final Class<?> documentType = explorer.loadClass("org.eclipse.jface.text.IDocument");
        private final Class<?> proposalType = explorer.loadClass("org.eclipse.jface.text.contentassist.ICompletionProposal");
        private final Class<?> implementation = explorer.loadClass("guru.interlis.dbeaver.editor.IqlProposal");
        private final Class<?> context = explorer.loadClass(implementation.getName() + "$Context");
        private final Object document = explorer.loadClass("org.eclipse.jface.text.Document").getConstructor().newInstance();
        private int caret;
        private Object source;
        private int applied;

        EditorCompletion() throws ReflectiveOperationException {}

        private Object context() {
            try {
                var constructor = context.getDeclaredConstructor(documentType, int.class, sourceType, long.class);
                constructor.setAccessible(true);
                return constructor.newInstance(document, caret, source, 0L);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        }

        private List<?> proposals() throws ReflectiveOperationException {
            return proposalsAt(caret);
        }

        private List<?> proposalsAt(int offset) throws ReflectiveOperationException {
            var compute = implementation.getDeclaredMethod("compute", context, Supplier.class, Runnable.class);
            compute.setAccessible(true);
            var constructor = context.getDeclaredConstructor(documentType, int.class, sourceType, long.class);
            constructor.setAccessible(true);
            return (List<?>) compute.invoke(null, constructor.newInstance(document, offset, source, 0L),
                    (Supplier<?>) this::context, (Runnable) () -> applied++);
        }

        private String label(Object proposal) throws ReflectiveOperationException {
            return (String) proposalType.getMethod("getDisplayString").invoke(proposal);
        }

        List<String> labels() throws ReflectiveOperationException {
            var labels = new ArrayList<String>();
            for (var proposal : proposals()) labels.add(label(proposal));
            return labels;
        }

        Object proposal(String label) throws ReflectiveOperationException {
            for (var proposal : proposals()) if (label.equals(label(proposal))) return proposal;
            throw new AssertionError("Missing proposal: " + label);
        }

        void apply(Object proposal) throws ReflectiveOperationException {
            assertFalse(((String) proposalType.getMethod("getAdditionalProposalInfo").invoke(proposal)).isBlank());
            proposalType.getMethod("apply", documentType).invoke(proposal, document);
        }

        void edit(String text, int caret) throws ReflectiveOperationException {
            documentType.getMethod("set", String.class).invoke(document, text);
            this.caret = caret;
        }

        String text() throws ReflectiveOperationException {
            return (String) documentType.getMethod("get").invoke(document);
        }
    }

    private static void awaitClosed(Object source) throws ReflectiveOperationException, InterruptedException {
        var isClosed = sourceType.getDeclaredMethod("isClosed");
        isClosed.setAccessible(true);
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!(Boolean) isClosed.invoke(source)) {
            assertTrue(System.nanoTime() < deadline, "Disconnect must invalidate the session");
            Thread.sleep(5);
        }
    }

    private static void assertOpenFailure(TestConnection connection, Object monitor, String message, String detail) {
        var failure = assertThrows(InvocationTargetException.class, () -> open(connection, monitor)).getCause();
        assertTrue(failure.getMessage().contains(message), failure::getMessage);
        assertTrue(failure.getMessage().contains(detail), failure::getMessage);
        assertNull(connection.source().get());
    }

    private record TestConnection(Object configuration, Object container, AtomicReference<Object> source) {}

    private static TestConnection connection(Path delivery, String files, String directories, String repositories)
            throws ReflectiveOperationException {
        var constructor = settingsType.getDeclaredConstructor(String.class, String.class, String.class);
        constructor.setAccessible(true);
        var locations = java.util.stream.Stream.of(directories, repositories).filter(text -> !text.isBlank())
                .collect(java.util.stream.Collectors.joining("\n"));
        var settings = constructor.newInstance(delivery.toString(), files, locations);
        var save = settingsType.getDeclaredMethod("save", configurationType);
        save.setAccessible(true);
        var config = configurationType.getConstructor().newInstance();
        save.invoke(settings, config);
        var copy = configurationType.getConstructor(configurationType).newInstance(config);
        var source = new AtomicReference<>();
        var container = Proxy.newProxyInstance(containerType.getClassLoader(), new Class<?>[]{containerType},
                (object, method, args) -> switch (method.getName()) {
                    case "getActualConnectionConfiguration", "getConnectionConfiguration" -> copy;
                    case "getDataSource" -> source.get();
                    case "getName" -> delivery.getFileName().toString();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        return new TestConnection(copy, container, source);
    }

    private static Object monitor() {
        return monitor(new AtomicBoolean(), ignored -> {});
    }

    private static Object monitor(AtomicBoolean cancelled, Consumer<String> tasks) {
        return Proxy.newProxyInstance(monitorType.getClassLoader(), new Class<?>[]{monitorType},
                (object, method, args) -> switch (method.getName()) {
                    case "isCanceled" -> cancelled.get();
                    case "subTask" -> { tasks.accept((String) args[0]); yield null; }
                    case "worked" -> null;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static Object current(TestConnection connection) throws ReflectiveOperationException {
        return sourceType.getMethod("current", containerType).invoke(null, connection.container());
    }

    private static Object open(TestConnection connection, Object monitor) throws ReflectiveOperationException {
        var source = provider.getClass().getMethod("openDataSource", monitorType, containerType)
                .invoke(provider, monitor, connection.container());
        connection.source().set(source);
        return source;
    }

    private static void shutdown(Object source) throws ReflectiveOperationException {
        sourceType.getMethod("shutdown", monitorType).invoke(source, monitor());
    }

    private static List<?> models(Object source) throws ReflectiveOperationException {
        return (List<?>) sourceType.getMethod("getModels").invoke(source);
    }

    private static List<?> children(Object entry) throws ReflectiveOperationException {
        return (List<?>) entry.getClass().getMethod("getEntries").invoke(entry);
    }

    private static Object model(Object source, String name) throws ReflectiveOperationException {
        return named(models(source), name);
    }

    private static Object child(Object entry, String name) throws ReflectiveOperationException {
        return named(children(entry), name);
    }

    private static Object named(List<?> entries, String name) throws ReflectiveOperationException {
        for (var entry : entries) {
            if (name.equals(entry.getClass().getMethod("getName").invoke(entry))) return entry;
        }
        throw new AssertionError("Missing " + name + " in " + values(entries, "getName"));
    }

    private static List<Object> values(List<?> nodes, String getter) throws ReflectiveOperationException {
        var values = new ArrayList<>();
        for (var node : nodes) values.add(node.getClass().getMethod(getter).invoke(node));
        return values;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "Timed out waiting for connection worker");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static Path onlyNewStore(List<Path> previous) throws IOException {
        var added = storeDirectories().stream().filter(path -> !previous.contains(path)).toList();
        assertEquals(1, added.size(), added::toString);
        return added.getFirst();
    }

    private static List<Path> storeDirectories() throws IOException {
        try (var paths = Files.list(TEMP)) {
            return paths.filter(path -> path.getFileName().toString().startsWith("interlis-explorer-")).sorted().toList();
        }
    }
}
