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

import com.univocity.parsers.csv.CsvWriter;
import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.marker.GitProvenance;
import org.openrewrite.prethink.table.ContextRegistry;
import org.openrewrite.prethink.table.ContextTables;
import org.openrewrite.prethink.table.ProjectMetadata;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static java.util.Collections.emptyList;
import static org.openrewrite.prethink.OrganizationalContext.*;

/**
 * Export data tables into a shared collection that spans many repositories.
 * <p>
 * This is the organizational counterpart to {@link ExportContext}. Where that
 * recipe writes one repository's context into that repository, this one appends
 * to combined CSVs in a directory that typically lives outside every repository
 * analyzed, so that a single agent started in that directory can reason across
 * the whole organization. Each combined CSV carries a leading {@code Repository}
 * column identifying where a row came from, and re-exporting a repository
 * replaces exactly that repository's rows.
 * <p>
 * Nothing is written to the repository being analyzed: the collection is updated
 * on the filesystem as a side effect, and this recipe produces no changes.
 */
@Value
@EqualsAndHashCode(callSuper = false)
public class ExportOrganizationalContext extends ScanningRecipe<ExportOrganizationalContext.Accumulator> {

    private static final String[] REPOSITORY_HEADERS = {
            REPOSITORY_COLUMN, "Organization", "Path", "Origin", "Branch", "Project name", "Project description"
    };

    /**
     * Data tables every recipe run can produce, describing the run rather than
     * the code. Left out when the composite declares no contexts to say what it
     * exports, so the collection is not filled with recipe bookkeeping.
     */
    private static final String CORE_TABLE_PACKAGE = "org.openrewrite.table.";

    @Option(displayName = "Target directory",
            description = "The directory the combined context is written to, which may be outside of the " +
                          "repository being analyzed so that every repository contributes to one central " +
                          "collection. Context files are written to `.moderne/context/` within it, mirroring " +
                          "the per-repository layout. A relative path, and no path at all, resolve against the " +
                          "working directory of the process running the recipe, so an absolute path is " +
                          "recommended.",
            required = false,
            example = "/var/lib/prethink/acme")
    @Nullable
    String targetDirectory;

    @Option(displayName = "Repository",
            description = "The name recorded in the `Repository` column for the rows contributed by this " +
                          "repository. If not specified, it is taken from the git remote as " +
                          "`origin/path@branch`, such as `github.com/acme/orders-service@main`. A repository " +
                          "without a git remote must be named here.",
            required = false,
            example = "acme/orders-service")
    @Nullable
    String repositoryName;

    @Option(displayName = "Display name",
            description = "The display name for this context, shown in agent configurations.",
            example = "Test Coverage")
    String displayName;

    @Option(displayName = "Short description",
            description = "A brief description of what context this provides to the model.",
            example = "Maps test methods to implementation methods they verify")
    String shortDescription;

    @Option(displayName = "Long description",
            description = "A detailed description of the context and how to use it.",
            example = "This context maps each test method to the implementation methods it calls...")
    String longDescription;

    @Option(displayName = "Data tables to export",
            description = "Fully qualified class names of DataTables to export to CSV. If not specified, the " +
                          "data tables the composite's `ExportContext` recipes declare are exported, so the " +
                          "collection holds the same context each repository does. A composite that declares " +
                          "none exports every data table that produced rows, other than rewrite's own run " +
                          "bookkeeping in `org.openrewrite.table`.",
            required = false,
            example = "org.openrewrite.prethink.table.TestMapping")
    @Nullable
    List<String> dataTables;

    @Option(displayName = "Data tables to exclude",
            description = "Fully qualified class names of DataTables to leave out. Useful when a composite " +
                          "contains recipes whose data tables are not context worth combining.",
            required = false,
            example = "org.openrewrite.table.SourcesFileResults")
    @Nullable
    List<String> excludeDataTables;

    @Option(displayName = "Repositories to retain",
            description = "The repositories that make up the collection, each as its `Repository` value or as " +
                          "its origin and path without a branch, such as `github.com/acme/orders-service`. When " +
                          "given, every export removes the rows of any other repository, so repositories " +
                          "deleted, archived, or renamed since they were analyzed drop out of the collection. " +
                          "If not specified, nothing is pruned.",
            required = false,
            example = "github.com/acme/orders-service")
    @Nullable
    List<String> retainRepositories;

    @Override
    public String getDisplayName() {
        return "Export organizational context files";
    }

    String description = "Export DataTables into combined CSV files in a shared directory that many " +
            "repositories contribute to, along with a markdown description file. Every row carries a " +
            "leading `Repository` column, and re-running for a repository replaces just that " +
            "repository's rows. With no data tables configured, whatever the composite discovered is " +
            "exported. The collection is written directly to the filesystem; the repository being " +
            "analyzed is left unchanged.";

    @Override
    public boolean causesAnotherCycle() {
        return true;
    }

    public static class Accumulator {
        @Nullable
        volatile GitProvenance provenance;

        /**
         * Exporting is a single filesystem update rather than a per-file edit,
         * so it happens on the first source file visited and is skipped for
         * every other. Guarded by the accumulator's monitor rather than a
         * compare-and-set so that recipes later in a composite -- the agent
         * config writer in particular -- observe a completed export even when
         * source files are visited in parallel.
         */
        boolean exported;
    }

    @Override
    public Accumulator getInitialValue(ExecutionContext ctx) {
        return new Accumulator();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Accumulator acc) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (acc.provenance == null && tree instanceof SourceFile) {
                    ((SourceFile) tree).getMarkers().findFirst(GitProvenance.class)
                            .ifPresent(provenance -> acc.provenance = provenance);
                }
                return tree;
            }
        };
    }

    @Override
    public Collection<SourceFile> generate(Accumulator acc, ExecutionContext ctx) {
        return emptyList();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (ctx.getCycle() == 1) {
                    // The data tables this recipe exports are populated by sibling recipes during
                    // this cycle's edit phase, so there is nothing to read yet. Unlike ExportContext
                    // this recipe generates no placeholder file to carry it into a second cycle --
                    // it changes no source file at all -- so ask for another cycle explicitly.
                    ctx.putMessage(Prethink.CYCLE_TRIGGER, true);
                } else if (ctx.getCycle() == 2) {
                    export(acc, ctx);
                }
                return tree;
            }
        };
    }

    private void export(Accumulator acc, ExecutionContext ctx) {
        synchronized (acc) {
            if (acc.exported) {
                return;
            }
            // Set before the work so a failure surfaces once, rather than being
            // retried for every remaining source file.
            acc.exported = true;

            String repository = repositoryId(acc.provenance, repositoryName);
            if (repository == null) {
                ctx.getOnError().accept(new IllegalStateException(
                        "Unable to tell which repository is being analyzed: it has no git remote, and no " +
                        "`repositoryName` was given. Nothing was written to " + targetPath(targetDirectory) + "."));
                return;
            }

            DataTableStore store = DataTableExecutionContextView.view(ctx).getDataTableStore();
            Map<String, String[]> contextByTableFqn = declaredContexts(store);
            // Multiple recipes can write the same table type, so collect every instance to concatenate its
            // rows. Rows are read back by class and group, so one instance per group: two instances that
            // share a group share their rows, and reading both would write those rows twice.
            Map<String, List<DataTable<?>>> instancesByFqn = new TreeMap<>();
            Map<String, Set<String>> groupsByFqn = new HashMap<>();
            for (DataTable<?> dataTable : store.getDataTables()) {
                String tableFqn = dataTable.getClass().getName();
                if (exports(tableFqn, contextByTableFqn) &&
                    groupsByFqn.computeIfAbsent(tableFqn, k -> new HashSet<>()).add(String.valueOf(dataTable.getGroup()))) {
                    instancesByFqn.computeIfAbsent(tableFqn, k -> new ArrayList<>()).add(dataTable);
                }
            }

            ProjectMetadata.Row project = projectMetadata(store);

            try {
                Layout layout = layout(targetDirectory);
                locked(layout, () -> write(layout, store, instancesByFqn, contextByTableFqn, repository,
                        acc.provenance, project));
            } catch (IOException e) {
                throw new UncheckedIOException(
                        "Unable to write the organizational Prethink context to " + targetPath(targetDirectory), e);
            }
        }
    }

    private void write(Layout layout, DataTableStore store, Map<String, List<DataTable<?>>> instancesByFqn,
                       Map<String, String[]> contextByTableFqn, String repository,
                       @Nullable GitProvenance provenance, ProjectMetadata.@Nullable Row project) throws IOException {
        Path repositoriesCsv = layout.context.resolve(REPOSITORIES_FILE);
        Path tablesCsv = layout.context.resolve(TABLES_FILE);
        Path contextsCsv = layout.context.resolve(CONTEXTS_FILE);
        // A repository already in the index may have left rows in tables it no longer
        // contributes to, which have to be rewritten to purge them. A repository being
        // exported for the first time can only add rows, so untouched tables are skipped.
        boolean previouslyExported = containsRepository(repositoriesCsv, repository);
        Map<String, String[]> tableIndex = readIndex(tablesCsv, TABLE_INDEX_HEADERS);
        Map<String, String[]> contextIndex = readIndex(contextsCsv, CONTEXT_INDEX_HEADERS);

        // Repositories no longer part of the collection, whose rows every table loses.
        Predicate<String> retained = retained(retainRepositories);
        Set<String> pruned = new HashSet<>();
        for (String indexed : readIndex(repositoriesCsv, REPOSITORY_HEADERS).keySet()) {
            if (!indexed.equals(repository) && !retained.test(indexed)) {
                pruned.add(indexed);
            }
        }
        Predicate<String> drop = pruned::contains;

        // Which file each table is combined into. The catalog is what decides, so a
        // name once given to a table stays with it; a table new to the collection gets
        // its short name unless another table already holds it, and its fully
        // qualified name otherwise -- two tables never share a file.
        Map<String, String> filenameByFqn = filenames(tableIndex, instancesByFqn.keySet());

        // How the composite being run groups its tables into named contexts, which is
        // the only place that grouping exists: the recipes that declare it write into
        // the repository, not into this collection.
        for (String[] context : contextByTableFqn.values()) {
            contextIndex.put(context[0], context);
        }

        Set<String> handled = new HashSet<>();
        Map<String, List<ColumnInfo>> columnsByFqn = new HashMap<>();
        for (Map.Entry<String, List<DataTable<?>>> entry : instancesByFqn.entrySet()) {
            String tableFqn = entry.getKey();
            List<DataTable<?>> instances = entry.getValue();
            List<ColumnInfo> columns = declaredColumns(instances.get(0));
            // Skip tables whose Row class can't be resolved at all -- without the schema
            // there is neither a header to write nor a schema to document.
            if (columns == null) {
                continue;
            }
            columnsByFqn.put(tableFqn, columns);
            String filename = filenameByFqn.get(tableFqn);
            handled.add(filename);
            boolean hasRows = mergeCsv(layout.context.resolve(filename), repository, headers(columns),
                    writer -> writeRows(store, instances, repository, columns, writer), drop);
            if (hasRows) {
                DataTable<?> table = instances.get(0);
                // A table keeps whichever context an earlier run filed it under; this run's
                // grouping, if it has one, is applied to the whole catalog below.
                String[] catalogued = tableIndex.get(filename);
                tableIndex.put(filename, new String[]{
                        filename, tableFqn, table.getDisplayName(), table.getDescription(),
                        catalogued == null ? "" : catalogued[4]});
            } else {
                tableIndex.remove(filename);
            }
        }

        // Sweep the rest of the collection for rows this repository left behind in tables it
        // no longer contributes to. Those tables are absent from this run's store, so this is
        // the only place they can be found -- and with a discovered table set, a composite
        // that changes between runs makes that the normal case rather than the exception.
        if (previouslyExported || !pruned.isEmpty()) {
            for (Path csv : tableFiles(layout.context)) {
                String filename = csv.getFileName().toString();
                if (!handled.contains(filename) && !purgeRepository(csv, repository, drop)) {
                    tableIndex.remove(filename);
                }
            }
        }

        mergeCsv(repositoriesCsv, repository, REPOSITORY_HEADERS, writer -> {
            writer.writeRow(
                    repository,
                    provenance == null ? "" : nullToEmpty(provenance.getOrganizationName()),
                    provenance == null ? "" : nullToEmpty(provenance.getRepositoryPath()),
                    provenance == null ? "" : nullToEmpty(provenance.getOrigin()),
                    provenance == null ? "" : nullToEmpty(provenance.getBranch()),
                    project == null ? "" : nullToEmpty(project.getName()),
                    project == null ? "" : nullToEmpty(project.getDescription()));
            return 1;
        }, drop);

        // A catalogued table whose combined CSV is no longer in the collection -- emptied
        // by the sweep above, dropped by a composite that stopped exporting it, or removed
        // by hand -- leaves the catalog, so nothing documents a file that is not there.
        tableIndex.values().removeIf(catalogued -> !Files.exists(layout.context.resolve(catalogued[0])));

        // The grouping describes the composite, not this repository, so it files every
        // table in the collection it covers rather than only the ones this repository
        // just contributed. A collection therefore takes on the layout of the composite
        // that knows about the most contexts as soon as any one repository is analyzed
        // by it, instead of only once every repository has been.
        for (String[] catalogued : tableIndex.values()) {
            String[] context = contextByTableFqn.get(catalogued[1]);
            if (context != null) {
                catalogued[4] = context[0];
            }
        }

        writeIndex(tablesCsv, TABLE_INDEX_HEADERS, tableIndex);

        // Documented from the catalog rather than from this run, so that a repository
        // with a narrower composite does not erase the description of a table other
        // repositories are still contributing to.
        Map<String, List<TableInfo>> tablesByContext = new TreeMap<>();
        for (String[] table : tableIndex.values()) {
            tablesByContext.computeIfAbsent(table[4], k -> new ArrayList<>())
                    .add(tableInfo(layout, table, columnsByFqn));
        }

        int repositories = repositoryCount(repositoriesCsv);

        // The umbrella this recipe is configured as, holding whatever no context claimed.
        Path umbrella = layout.context.resolve(toKebabCase(displayName) + ".md");
        List<TableInfo> unclaimed = tablesByContext.get("");
        if (unclaimed == null) {
            Files.deleteIfExists(umbrella);
        } else {
            writeIfChanged(umbrella, generateMarkdown(
                    displayName, shortDescription, longDescription, unclaimed, repositories));
        }

        // One markdown per context the collection knows about, mirroring the per-repository
        // layout. A catalogued context with nothing left backing it is removed along with
        // its markdown, which is safe to delete precisely because it is catalogued.
        for (Iterator<Map.Entry<String, String[]>> it = contextIndex.entrySet().iterator(); it.hasNext(); ) {
            String[] context = it.next().getValue();
            Path markdown = layout.context.resolve(contextFilename(context));
            List<TableInfo> tables = tablesByContext.get(context[0]);
            if (tables == null) {
                Files.deleteIfExists(markdown);
                it.remove();
            } else {
                writeIfChanged(markdown, generateMarkdown(
                        context[0], context[2], context[3], tables, repositories));
            }
        }

        writeIndex(contextsCsv, CONTEXT_INDEX_HEADERS, contextIndex);
    }

    /**
     * The markdown a catalogued context is documented in. Named from the context
     * itself rather than from the path the repository recorded, so a collection
     * lays its contexts out the same way whatever produced them.
     */
    private String contextFilename(String[] context) {
        return toKebabCase(context[0]) + ".md";
    }

    /**
     * How the composite being run groups its data tables into contexts, keyed by
     * data table, as recorded by the recipes exporting those contexts into the
     * repositories themselves.
     * <p>
     * Read by class name and column name rather than by type: the recipe that
     * declares a context is loaded by its own artifact's classloader, so the
     * {@code ContextTables} it writes is a different class from this one even
     * when both come from this module.
     */
    private Map<String, String[]> declaredContexts(DataTableStore store) {
        Map<String, String[]> byTable = new TreeMap<>();
        for (DataTable<?> table : store.getDataTables()) {
            if (!ContextTables.class.getName().equals(table.getClass().getName())) {
                continue;
            }
            List<ColumnInfo> columns = declaredColumns(table);
            if (columns == null) {
                continue;
            }
            for (Map<String, String> row : rows(store, table, columns)) {
                String context = row.get("Context");
                String dataTable = row.get("Data table");
                if (context == null || context.isEmpty() || dataTable == null || dataTable.isEmpty()) {
                    continue;
                }
                // A table two contexts both claim lands in one of them rather than being
                // documented twice: the one first by name, so the choice does not depend
                // on the order the store happens to list its tables in.
                String[] claimed = byTable.get(dataTable);
                if (claimed == null || context.compareTo(claimed[0]) < 0) {
                    byTable.put(dataTable, new String[]{
                            context,
                            toKebabCase(context) + ".md",
                            nullToEmpty(row.get("Short description")),
                            nullToEmpty(row.get("Long description"))});
                }
            }
        }
        return byTable;
    }

    /**
     * Whether a data table belongs in the collection, never when excluded. An
     * explicit set decides when one is configured. Otherwise the composite does:
     * the tables its {@code ExportContext} recipes declare are the ones it exports
     * into each repository, and so the ones worth combining. Only a composite that
     * declares no contexts at all falls back to everything it discovered, less
     * rewrite's own run bookkeeping.
     */
    private boolean exports(String tableFqn, Map<String, String[]> contextByTableFqn) {
        if (excludeDataTables != null && excludeDataTables.contains(tableFqn)) {
            return false;
        }
        if (dataTables != null && !dataTables.isEmpty()) {
            return dataTables.contains(tableFqn);
        }
        if (!contextByTableFqn.isEmpty()) {
            return contextByTableFqn.containsKey(tableFqn);
        }
        // How the contexts are laid out and registered, not something to read about in one of them.
        return !ContextTables.class.getName().equals(tableFqn) &&
               !ContextRegistry.class.getName().equals(tableFqn) &&
               !tableFqn.startsWith(CORE_TABLE_PACKAGE);
    }

    /**
     * The file each table is combined into: the name the catalog already gives it,
     * otherwise its short name, otherwise -- when that is taken by another table or
     * by one of the collection's own indexes -- its fully qualified name.
     */
    private Map<String, String> filenames(Map<String, String[]> tableIndex, Set<String> tableFqns) {
        Map<String, String> byFqn = new HashMap<>();
        Set<String> taken = new HashSet<>(Arrays.asList(REPOSITORIES_FILE, TABLES_FILE, CONTEXTS_FILE));
        for (String[] catalogued : tableIndex.values()) {
            byFqn.put(catalogued[1], catalogued[0]);
            taken.add(catalogued[0]);
        }
        for (String tableFqn : new TreeSet<>(tableFqns)) {
            if (byFqn.containsKey(tableFqn)) {
                continue;
            }
            String filename = tableToFilename(tableFqn);
            if (!taken.add(filename)) {
                filename = tableFqn + ".csv";
                taken.add(filename);
            }
            byFqn.put(tableFqn, filename);
        }
        return byFqn;
    }

    /**
     * Stream this repository's rows straight to the writer, so a table is never
     * held in memory, prefixing each with the repository it came from.
     */
    @SuppressWarnings("unchecked")
    private long writeRows(DataTableStore store, List<DataTable<?>> instances, String repository,
                           List<ColumnInfo> columns, CsvWriter writer) {
        long[] written = {0};
        String[] values = new String[columns.size() + 1];
        values[0] = repository;
        for (DataTable<?> instance : instances) {
            Class<? extends DataTable<Object>> dataTableClass = (Class<? extends DataTable<Object>>) instance.getClass();
            try (Stream<Object> rows = store.getRows(dataTableClass, instance.getGroup())) {
                rows.forEach(row -> {
                    written[0]++;
                    for (int i = 0; i < columns.size(); i++) {
                        Field field = columns.get(i).field;
                        try {
                            field.setAccessible(true);
                            Object value = field.get(row);
                            values[i + 1] = value == null ? "" : value.toString();
                        } catch (IllegalAccessException | RuntimeException e) {
                            values[i + 1] = "";
                        }
                    }
                    writer.writeRow((Object[]) values);
                });
            }
        }
        return written[0];
    }

    /**
     * Every row of a data table, as column display name to value. Used for the
     * few tables this recipe reads rather than copies, which -- like the tables
     * it copies -- can come from any artifact's classloader.
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, String>> rows(DataTableStore store, DataTable<?> table, List<ColumnInfo> columns) {
        List<Map<String, String>> rows = new ArrayList<>();
        Class<? extends DataTable<Object>> dataTableClass = (Class<? extends DataTable<Object>>) table.getClass();
        try (Stream<Object> stream = store.getRows(dataTableClass, table.getGroup())) {
            stream.forEach(row -> {
                Map<String, String> values = new HashMap<>();
                for (ColumnInfo column : columns) {
                    if (column.field == null) {
                        continue;
                    }
                    try {
                        column.field.setAccessible(true);
                        Object value = column.field.get(row);
                        values.put(column.displayName, value == null ? "" : value.toString());
                    } catch (IllegalAccessException | RuntimeException e) {
                        values.put(column.displayName, "");
                    }
                }
                rows.add(values);
            });
        }
        return rows;
    }

    private String generateMarkdown(String displayName, String shortDescription, String longDescription,
                                    List<TableInfo> tables, int repositories) {
        StringBuilder sb = new StringBuilder();

        sb.append("# ").append(displayName).append("\n\n");
        sb.append("## ").append(shortDescription).append("\n\n");
        sb.append(longDescription).append("\n\n");

        sb.append("This context is combined across ").append(repositories)
          .append(repositories == 1 ? " repository" : " repositories")
          .append(". Every row's first column, `").append(REPOSITORY_COLUMN)
          .append("`, identifies the repository it was extracted from; filter or group by it to scope a " +
                  "question to one repository, and join on it to follow something across several. See [`")
          .append(contextPath(REPOSITORIES_FILE)).append("`](").append(contextPath(REPOSITORIES_FILE))
          .append(") for the repositories included.\n\n");

        sb.append("## Data Tables\n\n");

        for (TableInfo table : tables) {
            String path = contextPath(table.filename);
            sb.append("### ").append(table.displayName).append("\n\n");
            sb.append("**File:** [`").append(path).append("`](").append(path).append(")\n\n");
            if (!table.description.isEmpty()) {
                sb.append(table.description).append("\n\n");
            }

            sb.append("| Column | Description |\n");
            sb.append("|--------|-------------|\n");
            sb.append("| ").append(REPOSITORY_COLUMN).append(" | The repository this row was extracted from. |\n");
            for (ColumnInfo column : table.columns) {
                sb.append("| ").append(column.displayName).append(" | ").append(column.description).append(" |\n");
            }
            sb.append("\n");
        }

        return sb.toString();
    }

    /**
     * Describe a catalogued table for the markdown.
     * <p>
     * The display name and description come from the catalog, so a table this run
     * contributed nothing to is still described. Its columns come from the row
     * class of the table this run exported, and otherwise from the combined CSV's
     * own header row -- which costs the per-column descriptions but keeps the
     * schema accurate for tables only other repositories contribute to.
     */
    private TableInfo tableInfo(Layout layout, String[] catalogued,
                                Map<String, List<ColumnInfo>> columnsByFqn) throws IOException {
        String filename = catalogued[0];
        List<ColumnInfo> columns = columnsByFqn.get(catalogued[1]);
        if (columns == null) {
            columns = new ArrayList<>();
            String[] headers = headersOf(layout.context.resolve(filename));
            if (headers != null) {
                // The first column is the repository column, documented separately.
                for (int i = 1; i < headers.length; i++) {
                    columns.add(new ColumnInfo(headers[i], "", null));
                }
            }
        }
        return new TableInfo(catalogued[2], catalogued[3], filename, columns);
    }

    private String[] headers(List<ColumnInfo> columns) {
        String[] headers = new String[columns.size() + 1];
        headers[0] = REPOSITORY_COLUMN;
        for (int i = 0; i < columns.size(); i++) {
            headers[i + 1] = columns.get(i).displayName;
        }
        return headers;
    }

    /**
     * The {@code @Column} annotated fields of a data table's row class, or
     * {@code null} when the table does not declare one the usual way.
     * <p>
     * The row class comes from the table instance the store holds rather than
     * from a lookup by name: every recipe artifact in a run is loaded by its own
     * classloader, so a table declared by another artifact -- which is most of
     * what a composite discovers -- is not resolvable by name from here.
     */
    private @Nullable List<ColumnInfo> declaredColumns(DataTable<?> table) {
        Class<?> rowClass;
        try {
            rowClass = table.getType();
        } catch (RuntimeException e) {
            // getType() reads the direct superclass's type argument, so a table that
            // reaches DataTable through an intermediate class has none to give. Skip
            // just that table rather than losing the rest of the collection.
            return null;
        }
        List<ColumnInfo> columns = new ArrayList<>();
        for (Field field : rowClass.getDeclaredFields()) {
            Column column = field.getAnnotation(Column.class);
            if (column != null) {
                columns.add(new ColumnInfo(column.displayName(), column.description(), field));
            }
        }
        return columns;
    }

    private String tableToFilename(String tableFqn) {
        // org.openrewrite.prethink.table.MethodDescriptions -> method-descriptions.csv
        return toKebabCase(tableFqn.substring(tableFqn.lastIndexOf('.') + 1)) + ".csv";
    }

    private String toKebabCase(String input) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (Character.isUpperCase(c)) {
                if (i > 0 && result.length() > 0 && result.charAt(result.length() - 1) != '-') {
                    result.append('-');
                }
                result.append(Character.toLowerCase(c));
            } else if (c == ' ' || c == '_') {
                if (result.length() > 0 && result.charAt(result.length() - 1) != '-') {
                    result.append('-');
                }
            } else {
                result.append(c);
            }
        }
        return result.toString();
    }

    private static String nullToEmpty(@Nullable String value) {
        return value == null ? "" : value;
    }

    @Value
    private static class TableInfo {
        String displayName;
        String description;
        String filename;
        List<ColumnInfo> columns;
    }

    /**
     * One column of a combined table. The backing field is present only when the
     * schema was read from a {@code $Row} class, which is also the only case in
     * which rows are being written through it.
     */
    @Value
    private static class ColumnInfo {
        String displayName;
        String description;

        @Nullable
        Field field;
    }
}
