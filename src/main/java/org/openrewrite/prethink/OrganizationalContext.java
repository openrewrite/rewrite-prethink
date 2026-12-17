/*
 * Copyright 2025 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.prethink;

import com.univocity.parsers.csv.CsvParser;
import com.univocity.parsers.csv.CsvParserSettings;
import com.univocity.parsers.csv.CsvWriter;
import com.univocity.parsers.csv.CsvWriterSettings;
import org.jspecify.annotations.Nullable;
import org.openrewrite.DataTable;
import org.openrewrite.DataTableStore;
import org.openrewrite.PathUtils;
import org.openrewrite.marker.GitProvenance;
import org.openrewrite.prethink.table.ProjectMetadata;

import java.io.IOException;
import java.io.Reader;
import java.io.StringWriter;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;
import static org.openrewrite.prethink.Prethink.CONTEXT_DIR;

/**
 * Filesystem plumbing shared by the organizational Prethink recipes.
 * <p>
 * Unlike the per-repository recipes, which express their output as source file
 * changes inside the repository being analyzed, these recipes write to a
 * directory that is deliberately <em>outside</em> any repository: one collection
 * that every repository analyzed contributes to, so an agent started there can
 * reason across all of them at once. That means writing to the filesystem
 * directly rather than through the changeset, and it means several repositories
 * -- analyzed in parallel threads by one {@code mod run}, or by separate
 * {@code mod run} invocations -- may be updating the same files at the same
 * time. Every update therefore runs under {@link #locked}, and the combined CSVs
 * are merged by streaming rather than by reading them into memory: a table
 * combined across an organization can be far larger than any single
 * repository's.
 */
final class OrganizationalContext {

    /**
     * The first column of every combined CSV, identifying which repository a row
     * was extracted from. It is what makes the tables of many repositories safe
     * to concatenate, and what an agent filters and joins on.
     */
    static final String REPOSITORY_COLUMN = "Repository";

    /**
     * Index of every repository in the collection, written alongside the
     * combined tables.
     */
    static final String REPOSITORIES_FILE = "repositories.csv";

    /**
     * Catalog of the combined tables: which data table produced each CSV, and how
     * that table describes itself.
     * <p>
     * A collection outlives the run that created any one of its tables. When the
     * set of tables is discovered from each run rather than configured up front, a
     * repository that contributes nothing to a table still has to be able to
     * describe it -- otherwise exporting a repository with a narrower composite
     * would silently shrink the description of a table other repositories are
     * still filling.
     */
    static final String TABLES_FILE = "tables.csv";

    static final String[] TABLE_INDEX_HEADERS =
            {"Table file", "Data table", "Display name", "Description", "Context"};

    /**
     * Catalog of the contexts the combined tables are grouped into: what each one
     * is called, how it describes itself, and which markdown file documents it.
     * <p>
     * The grouping is discovered from the composite being run, one repository at
     * a time, so it has to outlive the run that discovered it the same way the
     * table catalog does. Keeping it here rather than inferring it from the files
     * present also makes removal exact: a context is this recipe's to delete when
     * it is catalogued here, which is what keeps the sweep away from the markdown
     * other recipes write into the same directory.
     */
    static final String CONTEXTS_FILE = "contexts.csv";

    static final String[] CONTEXT_INDEX_HEADERS =
            {"Context", "Context file", "Short description", "Long description"};

    private static final String LOCK_FILE = ".prethink-lock";

    private OrganizationalContext() {
    }

    /**
     * Where an organizational collection keeps its files. The context directory
     * mirrors the per-repository layout ({@code .moderne/context/}) so that the
     * same conventions -- and the same agent instructions -- apply whether the
     * context describes one repository or a hundred.
     */
    static final class Layout {
        final Path root;
        final Path context;
        final Path lockFile;

        private Layout(Path root) {
            this.root = root;
            this.context = root.resolve(CONTEXT_DIR);
            this.lockFile = root.resolve(CONTEXT_DIR.getParent()).resolve(LOCK_FILE);
        }
    }

    /**
     * Resolve the target directory and create the context directory within it.
     * A relative target, and an unspecified one, resolve against the working
     * directory of the process running the recipe -- which is the directory
     * {@code mod run} was invoked from, not the path it was given, since every
     * repository in a run is analyzed by one process. Naming a directory is
     * therefore the only way to collect into somewhere else.
     */
    static Layout layout(@Nullable String targetDirectory) throws IOException {
        Layout layout = new Layout(targetPath(targetDirectory));
        Files.createDirectories(layout.context);
        return layout;
    }

    /**
     * Where a target directory resolves to, named in failures so that an
     * unspecified one is reported as the directory it actually resolved to.
     */
    static Path targetPath(@Nullable String targetDirectory) {
        return Paths.get(targetDirectory == null ? "" : targetDirectory).toAbsolutePath().normalize();
    }

    @FunctionalInterface
    interface IoTask {
        void run() throws IOException;
    }

    @FunctionalInterface
    interface RowSource {
        /**
         * Write this repository's rows, each beginning with the repository
         * column, and return how many were written.
         */
        long write(CsvWriter writer) throws IOException;
    }

    /**
     * Run an update to the collection while holding exclusive access to it,
     * against both other threads in this JVM and other processes.
     */
    static void locked(Layout layout, IoTask task) throws IOException {
        // The FileLock only excludes other processes: overlapping locks on one file from
        // within a single JVM are rejected outright rather than queued. So threads are
        // serialized first, on a monitor every copy of this class shares -- each recipe
        // artifact has its own classloader, and so its own statics, but interned strings
        // are one pool per JVM. Keyed by collection, so unrelated collections don't wait.
        synchronized (layout.lockFile.toString().intern()) {
            try (FileChannel channel = FileChannel.open(layout.lockFile, CREATE, WRITE);
                 FileLock ignored = channel.lock()) {
                task.run();
            }
        }
    }

    /**
     * The identity a repository contributes rows under: an explicit override when
     * one is given, otherwise the repository's git origin, path and branch, as
     * {@code github.com/acme/orders-service@main}. All three are needed: the same
     * path can be hosted on two servers, and two branches of one repository are
     * two different codebases. Returns {@code null} when there is neither an
     * override nor a git remote, since anything else -- a project's artifact id,
     * say -- is shared by unrelated repositories and would let one silently
     * replace another's rows.
     */
    static @Nullable String repositoryId(@Nullable GitProvenance provenance, @Nullable String override) {
        if (!isBlank(override)) {
            return normalize(override);
        }
        if (provenance == null) {
            return null;
        }
        String path = provenance.getRepositoryPath();
        if (isBlank(path)) {
            return null;
        }
        String origin = provenance.getRepositoryOrigin();
        String id = normalize(isBlank(origin) ? path : origin + "/" + path);
        String branch = provenance.getBranch();
        return isBlank(branch) ? id : id + "@" + branch.trim();
    }

    /**
     * The origin and path of a repository identity, without its branch, so that a
     * repository can be named without knowing which branch was analyzed.
     */
    static String withoutBranch(String repository) {
        int at = repository.indexOf('@');
        return at < 0 ? repository : repository.substring(0, at);
    }

    /**
     * Which repositories a collection keeps: every one when no list is given,
     * otherwise those listed by their full identity or by origin and path alone.
     */
    static Predicate<String> retained(@Nullable List<String> retainRepositories) {
        if (retainRepositories == null || retainRepositories.isEmpty()) {
            return repository -> true;
        }
        Set<String> retain = new HashSet<>();
        for (String repository : retainRepositories) {
            if (!isBlank(repository)) {
                retain.add(normalize(repository));
            }
        }
        if (retain.isEmpty()) {
            return repository -> true;
        }
        return repository -> retain.contains(repository) || retain.contains(withoutBranch(repository));
    }

    /**
     * Trim an identity and drop empty path segments, so the same repository named
     * with a stray slash or space is still the same repository.
     */
    private static String normalize(String id) {
        StringBuilder result = new StringBuilder();
        for (String segment : id.trim().split("[/\\\\]")) {
            String trimmed = segment.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (result.length() > 0) {
                result.append('/');
            }
            result.append(trimmed);
        }
        return result.toString();
    }

    /**
     * Where a repository's own files sit, relative to the directory holding them.
     * Slashes become directories; every other character outside letters, digits,
     * {@code . _ - @} is percent-encoded, as is a leading dot, so no segment can be
     * {@code .} or {@code ..}. The encoding is reversible ({@link #repositoryOfPath}),
     * so two repositories never share a file, and a file can be traced back to the
     * repository it belongs to.
     */
    static String pathOf(String repository) {
        StringBuilder path = new StringBuilder();
        for (String segment : repository.split("/")) {
            if (path.length() > 0) {
                path.append('/');
            }
            byte[] bytes = segment.getBytes(UTF_8);
            for (int i = 0; i < bytes.length; i++) {
                int b = bytes[i] & 0xff;
                boolean safe = (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9') ||
                               b == '_' || b == '-' || b == '@' || (b == '.' && i > 0);
                if (safe) {
                    path.append((char) b);
                } else {
                    path.append('%').append(String.format("%02X", b));
                }
            }
        }
        return path.toString();
    }

    /**
     * The repository a path produced by {@link #pathOf} belongs to.
     */
    static String repositoryOfPath(String path) {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '%' && i + 2 < path.length()) {
                bytes.write(Integer.parseInt(path.substring(i + 1, i + 3), 16));
                i += 2;
            } else {
                bytes.write(c);
            }
        }
        return new String(bytes.toByteArray(), UTF_8);
    }

    /**
     * Where a file in the collection sits relative to the collection root --
     * which is where an agent reading it runs, and so how it has to be named in
     * anything the agent is expected to act on.
     */
    static String contextPath(String filename) {
        return PathUtils.separatorsToUnix(CONTEXT_DIR.resolve(filename).toString());
    }

    /**
     * The first {@link ProjectMetadata} row a run discovered, which names the
     * repository when there is no git remote to name it and describes it in the
     * repository index.
     */
    static ProjectMetadata.@Nullable Row projectMetadata(DataTableStore store) {
        for (DataTable<?> dataTable : store.getDataTables()) {
            if (ProjectMetadata.class.getName().equals(dataTable.getClass().getName())) {
                try (Stream<ProjectMetadata.Row> rows = store.getRows(ProjectMetadata.class, dataTable.getGroup())) {
                    Optional<ProjectMetadata.Row> first = rows.findFirst();
                    if (first.isPresent()) {
                        return first.get();
                    }
                }
            }
        }
        return null;
    }

    /**
     * Replace one repository's rows in a combined CSV, leaving every other
     * repository's rows untouched.
     * <p>
     * The existing file is streamed into a temporary sibling with the new rows
     * inserted where the repository sorts, so the combined table is never held in
     * memory and its rows stay ordered by repository: exporting an unchanged
     * repository again leaves the file byte-for-byte identical. Columns are
     * matched by name, so rows contributed by other repositories survive a schema
     * change in the data table. Returns {@code false} when the merge left no rows
     * at all, in which case the file is deleted rather than left behind with only
     * headers.
     */
    static boolean mergeCsv(Path csvFile, String repository, String[] headers, RowSource rows) throws IOException {
        return mergeCsv(csvFile, repository, headers, rows, other -> false);
    }

    /**
     * {@link #mergeCsv(Path, String, String[], RowSource)}, also dropping the rows
     * of every other repository {@code drop} accepts -- those pruned from the
     * collection.
     */
    static boolean mergeCsv(Path csvFile, String repository, String[] headers, RowSource rows,
                            Predicate<String> drop) throws IOException {
        Path temporary = csvFile.resolveSibling(csvFile.getFileName() + ".tmp");
        long[] written = {0};
        boolean[] inserted = {false};
        CsvWriter writer = new CsvWriter(Files.newBufferedWriter(temporary, UTF_8), new CsvWriterSettings());
        try {
            writer.writeHeaders(headers);
            written[0] += copyOtherRepositories(csvFile, headers, writer, other ->
                    other.equals(repository) || drop.test(other), other -> {
                if (!inserted[0] && other.compareTo(repository) > 0) {
                    inserted[0] = true;
                    written[0] += rows.write(writer);
                }
            });
            if (!inserted[0]) {
                written[0] += rows.write(writer);
            }
        } finally {
            writer.close();
        }
        if (written[0] == 0) {
            Files.deleteIfExists(temporary);
            Files.deleteIfExists(csvFile);
            return false;
        }
        move(temporary, csvFile);
        return true;
    }

    @FunctionalInterface
    private interface BeforeRow {
        void accept(String repository) throws IOException;
    }

    private static long copyOtherRepositories(Path csvFile, String[] headers, CsvWriter writer,
                                              Predicate<String> skip, BeforeRow beforeRow) throws IOException {
        if (!Files.exists(csvFile)) {
            return 0;
        }
        long copied = 0;
        CsvParser parser = new CsvParser(parserSettings(headers.length));
        String[] values = new String[headers.length];
        try (Reader reader = Files.newBufferedReader(csvFile, UTF_8)) {
            parser.beginParsing(reader);
            int[] columns = null;
            String[] row;
            while ((row = parser.parseNext()) != null) {
                if (columns == null) {
                    // Headers are only available once the first record has been read.
                    columns = mapColumns(headers, parser.getContext().headers());
                }
                // columns[0] is where the repository column we wrote ended up.
                String rowRepository = columns[0] >= 0 && columns[0] < row.length && row[columns[0]] != null ?
                        row[columns[0]] : "";
                if (skip.test(rowRepository)) {
                    continue;
                }
                beforeRow.accept(rowRepository);
                for (int i = 0; i < headers.length; i++) {
                    int at = columns[i];
                    values[i] = at < 0 || at >= row.length || row[at] == null ? "" : row[at];
                }
                writer.writeRow((Object[]) values);
                copied++;
            }
        }
        return copied;
    }

    /**
     * Where each column of the schema being written sits in a file that was
     * written earlier, or {@code -1} for one that file does not have.
     * <p>
     * Matching by name rather than position is what lets rows contributed by
     * other repositories survive a data table gaining, losing, or reordering a
     * column. Repeated names are matched in order of occurrence, so a data table
     * that has a column of its own called {@code Repository} does not collide
     * with the one prepended here.
     */
    private static int[] mapColumns(String[] headers, String @Nullable [] existingHeaders) {
        Map<String, Deque<Integer>> positions = new HashMap<>();
        if (existingHeaders != null) {
            for (int i = 0; i < existingHeaders.length; i++) {
                if (existingHeaders[i] != null) {
                    positions.computeIfAbsent(existingHeaders[i], k -> new ArrayDeque<>()).add(i);
                }
            }
        }
        int[] mapping = new int[headers.length];
        for (int i = 0; i < headers.length; i++) {
            Deque<Integer> available = positions.get(headers[i]);
            mapping[i] = available == null || available.isEmpty() ? -1 : available.poll();
        }
        return mapping;
    }

    /**
     * Remove one repository's rows from a combined CSV without needing to know
     * which data table produced it, reusing the headers the file already has.
     * <p>
     * This is what keeps a discovered -- rather than configured -- set of tables
     * honest: a table a repository contributed to last time but not this time is
     * not in this run's data table store at all, so it can only be found by
     * sweeping the collection. Returns whether the file survived; a CSV left with
     * no rows is deleted.
     */
    static boolean purgeRepository(Path csvFile, String repository, Predicate<String> drop) throws IOException {
        if (!Files.exists(csvFile)) {
            return false;
        }
        String[] headers = headersOf(csvFile);
        if (headers == null) {
            Files.deleteIfExists(csvFile);
            return false;
        }
        return mergeCsv(csvFile, repository, headers, writer -> 0, drop);
    }

    /**
     * The header row of an existing CSV, or {@code null} when it has none.
     */
    static String @Nullable [] headersOf(Path csvFile) throws IOException {
        CsvParser parser = new CsvParser(parserSettings(64));
        try (Reader reader = Files.newBufferedReader(csvFile, UTF_8)) {
            parser.beginParsing(reader);
            parser.parseNext();
            String[] headers = parser.getContext().headers();
            parser.stopParsing();
            return headers;
        }
    }

    /**
     * Every combined table currently in the collection, other than the indexes
     * that describe the collection itself.
     */
    static List<Path> tableFiles(Path contextDir) throws IOException {
        List<Path> tables = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(contextDir, "*.csv")) {
            for (Path entry : entries) {
                String filename = entry.getFileName().toString();
                if (!REPOSITORIES_FILE.equals(filename) && !TABLES_FILE.equals(filename) &&
                    !CONTEXTS_FILE.equals(filename)) {
                    tables.add(entry);
                }
            }
        }
        Collections.sort(tables);
        return tables;
    }

    /**
     * A catalog, keyed by its first column and ordered so that the files
     * generated from it are stable across runs. Columns are matched by header
     * name, so a catalog written before a column existed reads back with that
     * column empty rather than failing.
     */
    static Map<String, String[]> readIndex(Path indexFile, String[] headers) throws IOException {
        Map<String, String[]> index = new TreeMap<>();
        if (!Files.exists(indexFile)) {
            return index;
        }
        CsvParser parser = new CsvParser(parserSettings(headers.length));
        try (Reader reader = Files.newBufferedReader(indexFile, UTF_8)) {
            parser.beginParsing(reader);
            int[] columns = null;
            String[] row;
            while ((row = parser.parseNext()) != null) {
                if (columns == null) {
                    columns = mapColumns(headers, parser.getContext().headers());
                }
                String[] values = new String[headers.length];
                for (int i = 0; i < values.length; i++) {
                    int at = columns[i];
                    values[i] = at < 0 || at >= row.length || row[at] == null ? "" : row[at];
                }
                if (!values[0].isEmpty()) {
                    index.put(values[0], values);
                }
            }
        }
        return index;
    }

    static void writeIndex(Path indexFile, String[] headers, Map<String, String[]> index) throws IOException {
        if (index.isEmpty()) {
            Files.deleteIfExists(indexFile);
            return;
        }
        StringWriter rendered = new StringWriter();
        CsvWriter writer = new CsvWriter(rendered, new CsvWriterSettings());
        try {
            writer.writeHeaders(headers);
            for (String[] row : index.values()) {
                writer.writeRow((Object[]) row);
            }
        } finally {
            writer.close();
        }
        // Small enough to render in memory, unlike the combined tables it describes.
        writeIfChanged(indexFile, rendered.toString());
    }

    /**
     * Whether a combined CSV already holds rows for a repository. Used to decide
     * whether a table this repository contributed nothing to still has to be
     * rewritten, to purge what an earlier run left behind.
     */
    static boolean containsRepository(Path csvFile, String repository) throws IOException {
        if (!Files.exists(csvFile)) {
            return false;
        }
        CsvParser parser = new CsvParser(parserSettings(8));
        try (Reader reader = Files.newBufferedReader(csvFile, UTF_8)) {
            parser.beginParsing(reader);
            int repositoryColumn = -1;
            String[] row;
            while ((row = parser.parseNext()) != null) {
                if (repositoryColumn < 0) {
                    repositoryColumn = mapColumns(new String[]{REPOSITORY_COLUMN}, parser.getContext().headers())[0];
                    if (repositoryColumn < 0) {
                        parser.stopParsing();
                        return false;
                    }
                }
                if (repositoryColumn < row.length && repository.equals(row[repositoryColumn])) {
                    parser.stopParsing();
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * How many repositories the collection currently holds.
     */
    static int repositoryCount(Path repositoriesCsv) throws IOException {
        if (!Files.exists(repositoriesCsv)) {
            return 0;
        }
        int count = 0;
        CsvParser parser = new CsvParser(parserSettings(8));
        try (Reader reader = Files.newBufferedReader(repositoriesCsv, UTF_8)) {
            parser.beginParsing(reader);
            while (parser.parseNext() != null) {
                count++;
            }
        }
        return count;
    }

    /**
     * Write a file only when its content would change, so that repeatedly
     * exporting an unchanged repository leaves the collection byte-for-byte
     * identical.
     */
    static void writeIfChanged(Path file, String content) throws IOException {
        if (Files.exists(file) && content.equals(new String(Files.readAllBytes(file), UTF_8))) {
            return;
        }
        Files.createDirectories(file.getParent());
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(temporary, content.getBytes(UTF_8));
        move(temporary, file);
    }

    static String read(Path file) throws IOException {
        return Files.exists(file) ? new String(Files.readAllBytes(file), UTF_8) : "";
    }

    private static CsvParserSettings parserSettings(int columns) {
        CsvParserSettings settings = new CsvParserSettings();
        settings.setHeaderExtractionEnabled(true);
        // Descriptions generated by AI recipes routinely exceed the 4096 character default.
        settings.setMaxCharsPerColumn(-1);
        settings.setMaxColumns(Math.max(512, columns * 2));
        return settings;
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, REPLACE_EXISTING, ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, REPLACE_EXISTING);
        }
    }

    private static boolean isBlank(@Nullable String value) {
        return value == null || value.trim().isEmpty();
    }
}
