/*
 * Copyright 2026 the original author or authors.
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

import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.marker.Markers;
import org.openrewrite.text.PlainText;
import org.openrewrite.text.PlainTextVisitor;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collection;
import java.util.regex.Pattern;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.openrewrite.prethink.Prethink.CONTEXT_DIR;

@Value
@EqualsAndHashCode(callSuper = false)
public class UpdateGitattributes extends ScanningRecipe<UpdateGitattributes.Accumulator> {

    private static final Path GITATTRIBUTES_PATH = Paths.get(".gitattributes");

    private static final String CONTEXT_ENTRY = ".moderne/context/** linguist-generated";

    private static final Pattern EXISTING_ENTRY = Pattern.compile(
            "^[ \\t]*/?\\.moderne/(?:\\*\\*|context/\\*{1,2})[ \\t][^\\n]*?(?<![-!])\\blinguist-generated(?:=true)?(?=\\s|$)",
            Pattern.MULTILINE
    );

    String displayName = "Update .gitattributes for Prethink context";

    String description = "Marks `.moderne/context/` as `linguist-generated` in `.gitattributes`, so GitHub " +
            "collapses changes to the generated context files in pull request diffs and excludes them from " +
            "language statistics. Only acts when context files exist in `.moderne/context/`, creating " +
            "`.gitattributes` if it does not exist yet.";

    @Data
    public static class Accumulator {
        boolean contextFilesExist;
        boolean gitattributesExists;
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
                if (tree instanceof SourceFile) {
                    Path path = ((SourceFile) tree).getSourcePath();
                    if (GITATTRIBUTES_PATH.equals(path)) {
                        acc.setGitattributesExists(true);
                    } else if (!acc.isContextFilesExist() &&
                               path.startsWith(CONTEXT_DIR) &&
                               path.toString().endsWith(".csv") &&
                               tree instanceof PlainText &&
                               UpdateGitignore.hasDataRows(((PlainText) tree).getText())) {
                        acc.setContextFilesExist(true);
                    }
                }
                return tree;
            }
        };
    }

    @Override
    public Collection<? extends SourceFile> generate(Accumulator acc, ExecutionContext ctx) {
        if (!acc.isContextFilesExist() || acc.isGitattributesExists()) {
            return emptyList();
        }
        return singletonList(PlainText.builder()
                .id(Tree.randomId())
                .sourcePath(GITATTRIBUTES_PATH)
                .markers(Markers.EMPTY)
                .text(CONTEXT_ENTRY + "\n")
                .build());
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        if (!acc.isContextFilesExist()) {
            return TreeVisitor.noop();
        }
        return new PlainTextVisitor<ExecutionContext>() {
            @Override
            public PlainText visitText(PlainText text, ExecutionContext ctx) {
                if (GITATTRIBUTES_PATH.equals(text.getSourcePath())) {
                    return text.withText(updateGitattributesContent(text.getText()));
                }
                return text;
            }
        };
    }

    static String updateGitattributesContent(String content) {
        if (EXISTING_ENTRY.matcher(content).find()) {
            return content;
        }
        if (content.trim().isEmpty()) {
            return CONTEXT_ENTRY + "\n";
        }
        String newline = content.contains("\r\n") ? "\r\n" : "\n";
        boolean hasTrailingNewline = content.endsWith("\n");
        StringBuilder sb = new StringBuilder(content);
        if (!hasTrailingNewline) {
            sb.append(newline);
        }
        sb.append(newline).append(CONTEXT_ENTRY);
        if (hasTrailingNewline) {
            sb.append(newline);
        }
        return sb.toString();
    }
}
