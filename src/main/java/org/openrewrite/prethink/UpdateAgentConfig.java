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

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.marker.Markers;
import org.openrewrite.prethink.table.ContextRegistry;
import org.openrewrite.text.PlainText;
import org.openrewrite.text.PlainTextVisitor;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Collections.emptyList;
import static java.util.stream.Collectors.joining;
import static org.openrewrite.PathUtils.separatorsToSystem;
import static org.openrewrite.PathUtils.separatorsToUnix;

/**
 * Recipe that updates coding agent configuration files (CLAUDE.md, .cursorrules, etc.)
 * to include references to Moderne Prethink context files.
 */
@Value
@EqualsAndHashCode(callSuper = false)
public class UpdateAgentConfig extends ScanningRecipe<UpdateAgentConfig.Accumulator> {

    transient ContextRegistry contextRegistry = new ContextRegistry(this);

    private static final String CONTEXT_SECTION_MARKER = "<!-- prethink-context -->";
    private static final String CONTEXT_TABLE_PLACEHOLDER = "{{CONTEXT_TABLE}}";
    // Match the full context section including both markers
    private static final String CONTEXT_FILES_PLACEHOLDER = "{{CONTEXT_FILES}}";
    // ExportContext writes `**File:**` for one file and `**Files:**` for a table split into pages
    private static final Pattern DATA_FILE_LINE_PATTERN = Pattern.compile("^\\*\\*Files?:\\*\\* (.*)$");
    private static final Pattern DATA_FILE_LINK_PATTERN = Pattern.compile("\\[`([^`]+)`\\]");
    private static final Pattern CONTEXT_SECTION_PATTERN = Pattern.compile(
            "<!-- prethink-context -->.*?<!-- /prethink-context -->",
            Pattern.DOTALL
    );

    private static final List<String> AGENT_CONFIG_FILES = Arrays.asList(
            "AGENTS.md",
            "CLAUDE.md",
            ".cursorrules",
            ".github/copilot-instructions.md"
    );

    @Option(displayName = "Target config files",
            description = "Which agent config files to update, creating any that do not exist yet. " +
                    "If not specified, updates all found files, creating `CLAUDE.md` when none exist.",
            required = false,
            example = "CLAUDE.md")
    @Nullable
    List<String> targetConfigFiles;

    @Option(displayName = "Template",
            description = "The template used to generate the context section. The `{{CONTEXT_TABLE}}` placeholder is " +
                          "replaced with the generated context table. If not specified, a bundled default template is used.",
            required = false,
            example = "## Available Context\n\n{{CONTEXT_TABLE}}")
    @Nullable
    String template;

    String displayName = "Update agent configuration files";

    String description = "Update coding agent configuration files (CLAUDE.md, .cursorrules, etc.) " +
               "to include references to Moderne Prethink context files in .moderne/context/.";

    @Value
    public static class Accumulator {
        /**
         * Context entries found from markdown files in .moderne/context/
         */
        List<ContextEntry> contextEntries;
        Set<String> foundConfigFiles;
    }

    @Value
    public static class ContextEntry {
        String displayName;
        String shortDescription;
        String contextFile;
        /**
         * The data files the context documents, each page of a split table separately.
         */
        List<DataFile> dataFiles;

        public ContextEntry(String displayName, String shortDescription, String contextFile) {
            this(displayName, shortDescription, contextFile, emptyList());
        }

        public ContextEntry(String displayName, String shortDescription, String contextFile,
                            List<DataFile> dataFiles) {
            this.displayName = displayName;
            this.shortDescription = shortDescription;
            this.contextFile = contextFile;
            this.dataFiles = dataFiles;
        }
    }

    @Value
    public static class DataFile {
        /**
         * The path from the repository root.
         */
        String path;
        /**
         * The display name of the table the file holds.
         */
        String description;
    }

    @Override
    public Accumulator getInitialValue(ExecutionContext ctx) {
        return new Accumulator(new ArrayList<>(), new HashSet<>());
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Accumulator acc) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof SourceFile) {
                    SourceFile sf = (SourceFile) tree;
                    String path = sf.getSourcePath().toString();

                    // Track context markdown files and extract their info
                    if (path.startsWith(separatorsToSystem(".moderne/context/")) && path.endsWith(".md")) {
                        if (sf instanceof PlainText) {
                            PlainText pt = (PlainText) sf;
                            ContextEntry entry = parseContextMarkdown(pt.getText(), path);
                            if (entry != null) {
                                acc.contextEntries.add(entry);
                            }
                        }
                    }

                    // Track agent config files
                    String fileName = sf.getSourcePath().getFileName().toString();
                    if (isConfigFile(path, fileName)) {
                        acc.foundConfigFiles.add(path);
                    }
                }
                return tree;
            }
        };
    }

    private @Nullable ContextEntry parseContextMarkdown(String content, String filePath) {
        // Parse the markdown to extract displayName (title) and shortDescription (first subheading)
        String displayName = null;
        String shortDescription = null;

        String[] lines = content.split("\n");
        for (String line : lines) {
            if (line.startsWith("# ") && displayName == null) {
                displayName = line.substring(2).trim();
            } else if (line.startsWith("## ") && displayName != null) {
                shortDescription = line.substring(3).trim();
                break;
            }
        }

        if (displayName != null && shortDescription != null) {
            String dir = separatorsToUnix(filePath);
            dir = dir.substring(0, dir.lastIndexOf('/') + 1);
            List<DataFile> dataFiles = new ArrayList<>();
            // Each file is labelled with its own table, the `### ` heading above its File(s) line
            String table = shortDescription;
            for (String line : lines) {
                if (line.startsWith("### ")) {
                    table = line.substring(4).trim();
                } else if (line.startsWith("## ")) {
                    table = shortDescription;
                }
                Matcher fileLine = DATA_FILE_LINE_PATTERN.matcher(line.trim());
                if (fileLine.matches()) {
                    Matcher links = DATA_FILE_LINK_PATTERN.matcher(fileLine.group(1));
                    while (links.find()) {
                        dataFiles.add(new DataFile(dir + links.group(1), table));
                    }
                }
            }
            return new ContextEntry(displayName, shortDescription, filePath, dataFiles);
        }
        return null;
    }

    @Override
    public Collection<? extends SourceFile> generate(Accumulator acc, ExecutionContext ctx) {
        List<SourceFile> generated = new ArrayList<>();

        // Record context entries to the data table
        for (ContextEntry entry : acc.contextEntries) {
            contextRegistry.insertRow(ctx, new ContextRegistry.Row(
                    entry.getDisplayName(),
                    entry.getShortDescription(),
                    entry.getContextFile()
            ));
        }

        // If no context entries found, nothing to do
        if (acc.contextEntries.isEmpty()) {
            return generated;
        }

        List<String> targets = targets();
        if (targets.isEmpty()) {
            // No targets specified: create CLAUDE.md only when no config files exist at all
            if (acc.foundConfigFiles.isEmpty()) {
                generated.add(newConfigFile("CLAUDE.md", acc));
            }
        } else {
            // Targets specified: create each target that does not exist yet
            for (String target : targets) {
                boolean exists = acc.foundConfigFiles.stream()
                        .anyMatch(path -> matchesTarget(path, target));
                if (!exists) {
                    generated.add(newConfigFile(target, acc));
                }
            }
        }

        return generated;
    }

    private List<String> targets() {
        if (targetConfigFiles == null) {
            return emptyList();
        }
        List<String> targets = new ArrayList<>(targetConfigFiles.size());
        for (String target : targetConfigFiles) {
            if (!StringUtils.isBlank(target)) {
                targets.add(target.trim());
            }
        }
        return targets;
    }

    private PlainText newConfigFile(String target, Accumulator acc) {
        return PlainText.builder()
                .id(Tree.randomId())
                .sourcePath(Paths.get(separatorsToSystem(target)))
                .markers(Markers.EMPTY)
                .text(generateContextSection(acc.contextEntries))
                .build();
    }

    private boolean isConfigFile(String path, String fileName) {
        if (AGENT_CONFIG_FILES.contains(separatorsToUnix(fileName)) ||
            AGENT_CONFIG_FILES.stream().anyMatch(separatorsToUnix(path)::endsWith)) {
            return true;
        }
        return targets().stream().anyMatch(target -> matchesTarget(path, target));
    }

    private boolean matchesTarget(String path, String target) {
        String unixPath = separatorsToUnix(path);
        String unixTarget = separatorsToUnix(target);
        return unixPath.equals(unixTarget) ||
               unixPath.endsWith("/" + unixTarget) ||
               Paths.get(path).getFileName().toString().equals(unixTarget);
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        return new PlainTextVisitor<ExecutionContext>() {
            @Override
            public PlainText visitText(PlainText text, ExecutionContext ctx) {
                String path = text.getSourcePath().toString();
                String fileName = text.getSourcePath().getFileName().toString();

                // Check if this is a config file we should update
                if (!isConfigFile(path, fileName)) {
                    return text;
                }

                // Skip if targeting specific files and this isn't one of them
                if (targetConfigFiles != null && !targetConfigFiles.isEmpty() &&
                    targetConfigFiles.stream().noneMatch(target -> matchesTarget(path, target))) {
                    return text;
                }

                // If no context entries found, nothing to do
                if (acc.contextEntries.isEmpty()) {
                    return text;
                }

                String content = text.getText();
                String newSection = generateContextSection(acc.contextEntries);

                // Check if context section already exists
                Matcher matcher = CONTEXT_SECTION_PATTERN.matcher(content);
                if (matcher.find()) {
                    // Replace existing section
                    content = matcher.replaceFirst(Matcher.quoteReplacement(newSection));
                } else {
                    // Add new section at the end
                    if (!content.endsWith("\n")) {
                        content += "\n";
                    }
                    content += "\n" + newSection;
                }

                return text.withText(content);
            }
        };
    }

    private String generateContextSection(List<ContextEntry> contextEntries) {
        String template = this.template != null ? this.template : loadTemplate();
        List<ContextEntry> sorted = new ArrayList<>(contextEntries);
        sorted.sort(Comparator.comparing(ContextEntry::getDisplayName));
        String contextTable = generateContextTable(sorted);
        // Replace the placeholder with the generated table. If the template omits the placeholder,
        // append the table at the end so the context is never silently dropped.
        String contextFiles = generateContextFiles(sorted);
        template = contextFiles.isEmpty() ?
                template.replace(CONTEXT_FILES_PLACEHOLDER + "\n\n", "").replace(CONTEXT_FILES_PLACEHOLDER, "") :
                template.replace(CONTEXT_FILES_PLACEHOLDER, contextFiles);
        String content = template.contains(CONTEXT_TABLE_PLACEHOLDER) ?
                template.replace(CONTEXT_TABLE_PLACEHOLDER, contextTable) :
                template + "\n\n" + contextTable;

        return CONTEXT_SECTION_MARKER + "\n" + content + "\n<!-- /prethink-context -->";
    }

    // Only the files the context markdown documents, since a file is not generated for every repository.
    // The lead-in belongs to the list, so it is left out when there is nothing to list.
    private String generateContextFiles(List<ContextEntry> contextEntries) {
        StringBuilder sb = new StringBuilder();
        for (ContextEntry entry : contextEntries) {
            for (DataFile dataFile : entry.getDataFiles()) {
                sb.append("- `").append(dataFile.getPath()).append("` — ").append(dataFile.getDescription()).append('\n');
            }
        }
        return sb.length() == 0 ? "" :
                "Only files that exist in this repository are listed:\n" + sb.toString().trim();
    }

    private String generateContextTable(List<ContextEntry> contextEntries) {
        StringBuilder sb = new StringBuilder();
        sb.append("| Context | Description | Details |\n");
        sb.append("|---------|-------------|--------|\n");

        for (ContextEntry entry : contextEntries) {
            sb.append("| ").append(entry.getDisplayName())
              .append(" | ").append(entry.getShortDescription())
              .append(" | [`").append(Paths.get(entry.getContextFile()).getFileName())
              .append("`](").append(entry.getContextFile()).append(") |\n");
        }

        return sb.toString().trim();
    }

    private String loadTemplate() {
        try (InputStream is = getClass().getResourceAsStream("/org/openrewrite/prethink/prompts/agent-config-section.txt")) {
            if (is == null) {
                throw new IllegalStateException("Template file not found: /org/openrewrite/prethink/prompts/agent-config-section.txt");
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                return reader.lines().collect(joining("\n"));
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load template file", e);
        }
    }
}
