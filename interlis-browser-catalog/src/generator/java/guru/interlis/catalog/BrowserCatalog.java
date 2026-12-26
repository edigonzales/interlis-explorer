package guru.interlis.catalog;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import guru.interlis.execution.CancellationToken;
import guru.interlis.repository.FetchPolicy;
import guru.interlis.repository.HttpSourceLoader;
import guru.interlis.repository.IndexPayload;
import guru.interlis.repository.RepositoryBase;
import guru.interlis.repository.RepositoryIndex;
import guru.interlis.repository.RepositoryIndexReader;
import guru.interlis.repository.SourceLocator;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Optional;

/** Builds ordered browser lookup tables from the five Solothurn indexes. */
public final class BrowserCatalog {
    private static final URI ROOT = URI.create("https://geo.so.ch/models/mirror/");
    private static final List<String> MIRRORS = List.of("interlis.ch", "kgk", "geoadmin", "vsa", "sia405");

    private BrowserCatalog() {}

    /** Writes a complete UTF-8 catalog atomically. Any failed index aborts the build. */
    public static void main(String[] args) throws Exception {
        var output = Path.of(args[0]).toAbsolutePath();
        var loader = new HttpSourceLoader();
        var catalog = new JsonObject();
        catalog.addProperty("formatVersion", 1);
        var repositories = new JsonArray();
        for (String mirror : MIRRORS) {
            var base = ROOT.resolve(mirror + "/");
            var source = loader.load(new SourceLocator(base.resolve("ilimodels.xml").toString()),
                    FetchPolicy.defaults(), CancellationToken.none());
            var index = new RepositoryIndexReader().read(new IndexPayload(source.text()), new RepositoryBase(base));
            var repository = encode(index);
            repository.addProperty("indexSha256", source.byteSha256());
            repositories.add(repository);
            System.out.println(mirror + ": " + index.models().size() + " entries");
        }
        catalog.add("repositories", repositories);
        Files.createDirectories(output.getParent());
        var temp = Files.createTempFile(output.getParent(), "catalog", ".tmp");
        try {
            Files.writeString(temp, catalog.toString());
            Files.move(temp, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static JsonObject encode(RepositoryIndex index) {
        var repository = new JsonObject();
        repository.addProperty("base", index.base().uri().toString());
        var models = new JsonArray();
        for (var model : index.models()) {
            String schema = model.schemaLanguage();
            if (!schema.equals("ili2_3") && !schema.equals("ili2_4")) continue;
            var version = Optional.of(model.version());
            var exact = index.select(model.name(), schema, version);
            var entry = new JsonObject();
            entry.addProperty("name", model.name());
            entry.addProperty("schema", schema);
            entry.addProperty("version", model.version());
            entry.addProperty("url", model.location().toString());
            String md5 = model.md5().filter(value -> value.matches("[0-9a-fA-F]{32}"))
                    .orElseThrow(() -> new IllegalArgumentException("Missing or invalid MD5 for " + model.location()));
            entry.addProperty("md5", md5.toLowerCase(java.util.Locale.ROOT));
            entry.addProperty("browseOnly", model.browseOnly());
            model.precursorVersion().ifPresent(value -> entry.addProperty("precursorVersion", value));
            entry.addProperty("selected", index.select(model.name(), schema, Optional.empty()).contains(model));
            entry.addProperty("ambiguous", exact.size() > 1);
            models.add(entry);
        }
        if (models.isEmpty()) throw new IllegalArgumentException("No supported models in " + index.base());
        repository.add("models", models);
        return repository;
    }
}
