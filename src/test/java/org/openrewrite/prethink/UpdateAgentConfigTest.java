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

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.Tree;
import org.openrewrite.marker.GitProvenance;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.test.SourceSpecs.text;

class UpdateAgentConfigTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new UpdateAgentConfig(null, null));
    }

    @DocumentExample
    @Test
    void addsContextSectionToClaudeMd() {
        rewriteRun(
          // Context markdown file (scanner needs to find it to extract metadata)
          text(
            //language=Markdown
            """
              # Test Coverage

              ## Maps test methods to implementation methods they verify

              This context maps each test method to the implementation methods it calls.

              ## Data Tables

              ### Test Mapping

              **File:** [`test-mapping.csv`](test-mapping.csv)
              """,
            spec -> spec.path(".moderne/context/test-coverage.md")
          ),
          // CLAUDE.md file to be updated
          text(
            //language=Markdown
            """
              # Project Documentation

              This is my project.
              """,
            spec -> spec.path("CLAUDE.md").after(after ->
              assertThat(after)
                // Check section markers
                .contains("<!-- prethink-context -->")
                .contains("<!-- /prethink-context -->")
                // Check section content
                .contains("## Moderne Prethink Context")
                .contains("Moderne Prethink")
                // Check context table
                .contains("| Test Coverage |")
                .contains("test-coverage.md")
                // Check for template content (agent instructions)
                .contains("IMPORTANT: Before exploring source code")
                .contains("search for existing shared code")
                .contains("A missing row does NOT prove that nothing exists")
                .contains("Only files that exist in this repository are listed")
                .doesNotContain("searching multiple source files")
                .contains("### Usage Pattern")
                // Verify original content preserved
                .contains("# Project Documentation")
                .contains("This is my project.")
                .actual())
          )
        );
    }

    @Test
    void addsContextSectionToCopilotInstructions() {
        rewriteRun(
          spec -> spec.recipe(new UpdateAgentConfig(List.of(".github/copilot-instructions.md"), null)),
          // Context markdown file (scanner needs to find it to extract metadata)
          text(
            //language=Markdown
            """
              # Test Coverage

              ## Maps test methods to implementation methods they verify

              This context maps each test method to the implementation methods it calls.

              ## Data Tables

              ### Test Mapping

              **File:** [`test-mapping.csv`](test-mapping.csv)
              """,
            spec -> spec.path(".moderne/context/test-coverage.md")
          ),
          // CLAUDE.md file to be updated
          text(
            //language=Markdown
            """
              # Project Documentation

              This is my project.
              """,
            spec -> spec.path(".github/copilot-instructions.md").after(after ->
              assertThat(after)
                // Check section markers
                .contains("<!-- prethink-context -->")
                .contains("<!-- /prethink-context -->")
                // Check section content
                .contains("## Moderne Prethink Context")
                .contains("Moderne Prethink")
                // Check context table
                .contains("| Test Coverage |")
                .contains("test-coverage.md")
                // Check for template content (agent instructions)
                .contains("IMPORTANT: Before exploring source code")
                .contains("### Usage Pattern")
                // Verify original content preserved
                .contains("# Project Documentation")
                .contains("This is my project.")
                .actual())
          )
        );
    }

    @Test
    void updatesMultipleContextFiles() {
        rewriteRun(
          // Multiple context markdown files
          text(
            //language=Markdown
            """
              # Code Comprehension

              ## AI-generated descriptions for classes and methods

              This context provides descriptions for code.
              """,
            spec -> spec.path(".moderne/context/code-comprehension.md")
          ),
          text(
            //language=Markdown
            """
              # Test Coverage

              ## Maps test methods to implementation methods

              This context maps tests to implementations.
              """,
            spec -> spec.path(".moderne/context/test-coverage.md")
          ),
          // CLAUDE.md file to be updated
          text(
            //language=Markdown
            """
              # Project Documentation

              This is my project.
              """,
            spec -> spec.path("CLAUDE.md").after(after ->
              assertThat(after)
                // Check both context entries appear in table
                .contains("| Code Comprehension |")
                .contains("| Test Coverage |")
                .contains("code-comprehension.md")
                .contains("test-coverage.md")
                // Check section structure
                .contains("<!-- prethink-context -->")
                .contains("<!-- /prethink-context -->")
                .actual())
          )
        );
    }

    @Test
    void replacesExistingContextSection() {
        rewriteRun(
          // New context file
          text(
            //language=Markdown
            """
              # Test Coverage

              ## Maps tests to implementations

              This context maps tests.
              """,
            spec -> spec.path(".moderne/context/test-coverage.md")
          ),
          // CLAUDE.md with existing context section
          text(
            //language=Markdown
            """
              # Project Documentation

              <!-- prethink-context -->
              ## Moderne Prethink Context

              This repository has pre-generated context files from [Moderne Prethink](https://www.moderne.io).
              Use these files to understand the codebase structure and implementation details.

              | Context | Description | Details |
              |---------|-------------|--------|
              | Old Context | Old description | [`old-context.md`](.moderne/context/old-context.md) |

              <!-- /prethink-context -->

              ## Other Section
              """,
            spec -> spec.path("CLAUDE.md").after(after ->
              assertThat(after)
                // New context should be present
                .contains("| Test Coverage |")
                .contains("test-coverage.md")
                // Old context should be gone
                .doesNotContain("Old Context")
                .doesNotContain("old-context.md")
                // Other section should still be there
                .contains("## Other Section")
                // Verify section structure
                .contains("<!-- prethink-context -->")
                .contains("<!-- /prethink-context -->")
                .actual())
          )
        );
    }

    @Test
    void createsClaudeMdIfNoConfigExists() {
        rewriteRun(
          spec -> spec.expectedCyclesThatMakeChanges(1)
            .afterRecipe(run -> {
                var hasClaudeMd = run.getChangeset().getAllResults().stream()
                  .anyMatch(r -> r.getAfter() != null &&
                    "CLAUDE.md".equals(r.getAfter().getSourcePath().toString()));
                assertThat(hasClaudeMd).isTrue();
            }),
          // Only context markdown file exists, no config file
          text(
            //language=Markdown
            """
              # Test Coverage

              ## Maps tests to implementations

              This context maps tests.
              """,
            spec -> spec.path(".moderne/context/test-coverage.md")
          )
        );
    }

    @Test
    void createsAllTargetConfigFilesWhenNoneExist() {
        rewriteRun(
          spec -> spec.recipe(new UpdateAgentConfig(List.of("CLAUDE.md", "AGENTS.md"), null))
            .expectedCyclesThatMakeChanges(1)
            .afterRecipe(run -> {
                List<String> created = run.getChangeset().getAllResults().stream()
                  .filter(r -> r.getBefore() == null && r.getAfter() != null)
                  .map(r -> r.getAfter().getSourcePath().toString())
                  .toList();
                assertThat(created).containsExactlyInAnyOrder("CLAUDE.md", "AGENTS.md");
            }),
          // Only context markdown file exists, no config files
          text(
            //language=Markdown
            """
              # Test Coverage

              ## Maps tests to implementations

              This context maps tests.
              """,
            spec -> spec.path(".moderne/context/test-coverage.md")
          )
        );
    }

    @Test
    void blankTargetFallsBackToDefaultBehavior() {
        rewriteRun(
          spec -> spec.recipe(new UpdateAgentConfig(List.of(""), null))
            .expectedCyclesThatMakeChanges(1)
            .afterRecipe(run -> {
                List<String> created = run.getChangeset().getAllResults().stream()
                  .filter(r -> r.getBefore() == null && r.getAfter() != null)
                  .map(r -> r.getAfter().getSourcePath().toString())
                  .toList();
                assertThat(created).containsExactly("CLAUDE.md");
            }),
          text(
            //language=Markdown
            """
              # Test Coverage

              ## Maps tests to implementations

              This context maps tests.
              """,
            spec -> spec.path(".moderne/context/test-coverage.md")
          )
        );
    }

    @Test
    void skipsBlankTargetsAmongValidOnes() {
        rewriteRun(
          spec -> spec.recipe(new UpdateAgentConfig(List.of("CLAUDE.md", "", "  ", "AGENTS.md"), null))
            .expectedCyclesThatMakeChanges(1)
            .afterRecipe(run -> {
                List<String> created = run.getChangeset().getAllResults().stream()
                  .filter(r -> r.getBefore() == null && r.getAfter() != null)
                  .map(r -> r.getAfter().getSourcePath().toString())
                  .toList();
                assertThat(created).containsExactlyInAnyOrder("CLAUDE.md", "AGENTS.md");
            }),
          text(
            //language=Markdown
            """
              # Test Coverage

              ## Maps tests to implementations

              This context maps tests.
              """,
            spec -> spec.path(".moderne/context/test-coverage.md")
          )
        );
    }

    @Test
    void createsMissingAndUpdatesExistingTargets() {
        rewriteRun(
          spec -> spec.recipe(new UpdateAgentConfig(List.of("CLAUDE.md", "AGENTS.md"), null))
            .expectedCyclesThatMakeChanges(1)
            .afterRecipe(run -> {
                List<String> created = run.getChangeset().getAllResults().stream()
                  .filter(r -> r.getBefore() == null && r.getAfter() != null)
                  .map(r -> r.getAfter().getSourcePath().toString())
                  .toList();
                assertThat(created).containsExactly("AGENTS.md");
            }),
          text(
            //language=Markdown
            """
              # Test Coverage

              ## Maps tests to implementations

              This context maps tests.
              """,
            spec -> spec.path(".moderne/context/test-coverage.md")
          ),
          // CLAUDE.md already exists and should be updated in place
          text(
            //language=Markdown
            """
              # Project Documentation

              This is my project.
              """,
            spec -> spec.path("CLAUDE.md").after(after ->
              assertThat(after)
                .contains("<!-- prethink-context -->")
                .contains("| Test Coverage |")
                .contains("# Project Documentation")
                .actual())
          )
        );
    }

    @Test
    void updatesAllTargetsButNotOtherConfigFiles() {
        rewriteRun(
          spec -> spec.recipe(new UpdateAgentConfig(List.of("CLAUDE.md", "AGENTS.md"), null)),
          text(
            //language=Markdown
            """
              # Test Coverage

              ## Maps tests to implementations

              This context maps tests.
              """,
            spec -> spec.path(".moderne/context/test-coverage.md")
          ),
          // Both targets exist and should be updated
          text(
            //language=Markdown
            """
              # Project Documentation

              This is my project.
              """,
            spec -> spec.path("CLAUDE.md").after(after ->
              assertThat(after)
                .contains("<!-- prethink-context -->")
                .contains("| Test Coverage |")
                .actual())
          ),
          text(
            //language=Markdown
            """
              # Agent Instructions

              Instructions for agents.
              """,
            spec -> spec.path("AGENTS.md").after(after ->
              assertThat(after)
                .contains("<!-- prethink-context -->")
                .contains("| Test Coverage |")
                .actual())
          ),
          // A config file that is not targeted should be left alone
          text(
            //language=Markdown
            """
              # Cursor rules
              """,
            spec -> spec.path(".cursorrules")
          )
        );
    }

    @Test
    void updatesCustomTargetConfigFile() {
        rewriteRun(
          spec -> spec.recipe(new UpdateAgentConfig(List.of(".windsurfrules"), null)),
          text(
            //language=Markdown
            """
              # Test Coverage

              ## Maps tests to implementations

              This context maps tests.
              """,
            spec -> spec.path(".moderne/context/test-coverage.md")
          ),
          // A file outside the well-known config file names can still be targeted
          text(
            //language=Markdown
            """
              # Windsurf rules
              """,
            spec -> spec.path(".windsurfrules").after(after ->
              assertThat(after)
                .contains("<!-- prethink-context -->")
                .contains("| Test Coverage |")
                .contains("# Windsurf rules")
                .actual())
          )
        );
    }

    @Test
    void usesCustomTemplateWhenProvided() {
        rewriteRun(
          spec -> spec.recipe(new UpdateAgentConfig(null,
            //language=Markdown
            """
              ## My Task Context

              Only the context files below are relevant to this task.

              {{CONTEXT_TABLE}}
              """)),
          // Context markdown file (scanner needs to find it to extract metadata)
          text(
            //language=Markdown
            """
              # Test Coverage

              ## Maps test methods to implementation methods they verify

              This context maps each test method to the implementation methods it calls.
              """,
            spec -> spec.path(".moderne/context/test-coverage.md")
          ),
          // CLAUDE.md file to be updated
          text(
            //language=Markdown
            """
              # Project Documentation

              This is my project.
              """,
            spec -> spec.path("CLAUDE.md").after(after ->
              assertThat(after)
                // Check section markers
                .contains("<!-- prethink-context -->")
                .contains("<!-- /prethink-context -->")
                // Custom template content is used
                .contains("## My Task Context")
                .contains("Only the context files below are relevant to this task.")
                // Context table is still rendered into the placeholder
                .contains("| Test Coverage |")
                .contains("test-coverage.md")
                // Bundled default template content is NOT present
                .doesNotContain("## Moderne Prethink Context")
                .doesNotContain("IMPORTANT: Before exploring source code")
                // Verify original content preserved
                .contains("# Project Documentation")
                .contains("This is my project.")
                .actual())
          )
        );
    }

    @Test
    void appendsContextTableWhenTemplateOmitsPlaceholder() {
        rewriteRun(
          spec -> spec.recipe(new UpdateAgentConfig(null,
            //language=Markdown
            """
              ## My Task Context

              Only the context files below are relevant to this task.
              """)),
          // Context markdown file (scanner needs to find it to extract metadata)
          text(
            //language=Markdown
            """
              # Test Coverage

              ## Maps test methods to implementation methods they verify

              This context maps each test method to the implementation methods it calls.
              """,
            spec -> spec.path(".moderne/context/test-coverage.md")
          ),
          // CLAUDE.md file to be updated
          text(
            //language=Markdown
            """
              # Project Documentation

              This is my project.
              """,
            spec -> spec.path("CLAUDE.md").after(after ->
              assertThat(after)
                // Check section markers
                .contains("<!-- prethink-context -->")
                .contains("<!-- /prethink-context -->")
                // Custom template content is used
                .contains("## My Task Context")
                .contains("Only the context files below are relevant to this task.")
                // Context table is appended even though the template omits the placeholder
                .contains("| Test Coverage |")
                .contains("test-coverage.md")
                // Verify original content preserved
                .contains("# Project Documentation")
                .contains("This is my project.")
                .actual())
          )
        );
    }

    @Test
    void noChangesWhenNoContextFiles() {
        rewriteRun(
          // CLAUDE.md exists but no context markdown files
          text(
            //language=Markdown
            """
              # Project Documentation

              This is my project.
              """,
            spec -> spec.path("CLAUDE.md")
          )
        );
    }

    @Test
    void namesOnlyDataFilesThatTheContextDocuments() {
        rewriteRun(
          text(
            //language=Markdown
            """
              # Service Endpoints

              ## HTTP endpoints exposed by the application

              ## Data Tables

              ### Service endpoints

              **File:** [`service-endpoints.csv`](service-endpoints.csv)
              """,
            spec -> spec.path(".moderne/context/service-endpoints.md")
          ),
          text(
            "# Project\n",
            spec -> spec.path("CLAUDE.md").after(after ->
              assertThat(after)
                .contains("Only files that exist in this repository are listed:\n- `.moderne/context/service-endpoints.csv`")
                .doesNotContain("database-connections.csv")
                .doesNotContain("messaging-connections.csv")
                .doesNotContain("method-descriptions")
                .doesNotContain("Test summary")
                .actual())
          )
        );
    }

    @Test
    void sectionIsIdenticalWhateverCommitTheContextCameFrom() {
        // The section is committed with the repository, so a commit in it would change on every run
        // and could never equal HEAD. Staleness is judged from the history of .moderne/context instead.
        String[] sections = new String[2];
        for (int i = 0; i < 2; i++) {
            int run = i;
            GitProvenance git = new GitProvenance(Tree.randomId(), "https://github.com/acme/app", "main",
              (run == 0 ? "0123456789abcdef" : "fedcba9876543210").repeat(2) + "01234567", null, null, null);
            rewriteRun(
              text(
                //language=Markdown
                """
                  # Test Coverage

                  ## Maps test methods to implementation methods they verify
                  """,
                spec -> spec.path(".moderne/context/test-coverage.md").markers(git)
              ),
              text(
                "# Project\n",
                spec -> spec.path("CLAUDE.md").markers(git).after(after -> {
                    assertThat(after)
                      .doesNotContain("0123456789abcdef")
                      .doesNotContain("fedcba9876543210")
                      // no context documents a data file, so there is no list to introduce
                      .doesNotContain("Only files that exist")
                      .contains("git log -1 --format=%H -- .moderne/context")
                      // an empty answer means the context was never committed: unknown, not fresh
                      .contains("prints nothing")
                      .contains("treat the context as possibly stale");
                    sections[run] = after;
                    return after;
                })
              )
            );
        }
        assertThat(sections[0]).isEqualTo(sections[1]);
    }

    @Test
    void rerunningOnItsOwnOutputChangesNothing() {
        String[] generated = new String[1];
        String context = """
          # Test Coverage

          ## Maps test methods to implementation methods they verify

          ## Data Tables

          ### Test mapping

          **File:** [`test-mapping.csv`](test-mapping.csv)
          """;
        rewriteRun(
          text(context, spec -> spec.path(".moderne/context/test-coverage.md")),
          text("# Project\n", spec -> spec.path("CLAUDE.md").after(after -> {
              generated[0] = after;
              return after;
          }))
        );
        rewriteRun(
          text(context, spec -> spec.path(".moderne/context/test-coverage.md")),
          text(generated[0], spec -> spec.path("CLAUDE.md"))
        );
    }

    @Test
    void labelsEachDataFileWithItsOwnTable() {
        rewriteRun(
          text(
            //language=Markdown
            """
              # Architecture

              ## FINOS CALM architecture diagram

              ## Data Tables

              ### Service endpoints

              **File:** [`service-endpoints.csv`](service-endpoints.csv)

              ### Data assets

              **File:** [`data-assets.csv`](data-assets.csv)
              """,
            spec -> spec.path(".moderne/context/architecture.md")
          ),
          text(
            "# Project\n",
            spec -> spec.path("CLAUDE.md").after(after ->
              assertThat(after)
                .contains("- `.moderne/context/service-endpoints.csv` — Service endpoints")
                .contains("- `.moderne/context/data-assets.csv` — Data assets")
                .doesNotContain("csv` — FINOS CALM")
                .actual())
          )
        );
    }

    @Test
    void listsEveryPageOfASplitTable() {
        rewriteRun(
          text(
            //language=Markdown
            """
              # Method Quality

              ## Quality metrics per method

              ## Data Tables

              ### Method quality metrics

              **Files:** [`method-quality-metrics.csv`](method-quality-metrics.csv), [`method-quality-metrics-002.csv`](method-quality-metrics-002.csv)

              _Split across 2 files; read them together (e.g. `method-quality-metrics*.csv`)._
              """,
            spec -> spec.path(".moderne/context/method-quality.md")
          ),
          text(
            "# Project\n",
            spec -> spec.path("CLAUDE.md").after(after ->
              assertThat(after)
                .contains("- `.moderne/context/method-quality-metrics.csv` — Method quality metrics")
                .contains("- `.moderne/context/method-quality-metrics-002.csv` — Method quality metrics")
                .actual())
          )
        );
    }

    @Test
    void ignoresCsvFilesWithoutMarkdown() {
        // CSV files alone should not trigger updates - only markdown description files
        rewriteRun(
          // CSV file without corresponding markdown
          text(
            //language=csv
            "header\ndata",
            spec -> spec.path(".moderne/context/test-mapping.csv")
          ),
          // CLAUDE.md should not be modified
          text(
            //language=Markdown
            """
              # Project Documentation

              This is my project.
              """,
            spec -> spec.path("CLAUDE.md")
          )
        );
    }
}
