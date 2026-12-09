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

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpecs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.test.SourceSpecs.text;

class UpdateGitattributesTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new UpdateGitattributes());
    }

    private static SourceSpecs contextCsv() {
        return text(
          "Header\ndata row\n",
          spec -> spec.path(".moderne/context/test-mapping.csv")
        );
    }

    @DocumentExample
    @Test
    void appendsEntryToExistingGitattributes() {
        rewriteRun(
          text(
            """
              * text eol=lf
              *.bat text eol=crlf
              """,
            """
              * text eol=lf
              *.bat text eol=crlf

              .moderne/context/** linguist-generated
              """,
            spec -> spec.path(".gitattributes")
          ),
          contextCsv()
        );
    }

    @Test
    void createsGitattributesWhenMissing() {
        rewriteRun(
          text(
            null,
            """
              .moderne/context/** linguist-generated
              """,
            spec -> spec.path(".gitattributes")
          ),
          contextCsv()
        );
    }

    @Test
    void appendsEntryWithoutTrailingNewline() {
        rewriteRun(
          text(
            "* text eol=lf",
            "* text eol=lf\n\n.moderne/context/** linguist-generated",
            spec -> spec.path(".gitattributes")
          ),
          contextCsv()
        );
    }

    @Test
    void ignoresEntryForOtherModerneFile() {
        rewriteRun(
          text(
            """
              .moderne/calm.json linguist-generated
              """,
            """
              .moderne/calm.json linguist-generated

              .moderne/context/** linguist-generated
              """,
            spec -> spec.path(".gitattributes")
          ),
          contextCsv()
        );
    }

    @Test
    void ignoresDirectoryPatternThatMatchesNoFiles() {
        rewriteRun(
          text(
            """
              .moderne/context/ linguist-generated
              """,
            """
              .moderne/context/ linguist-generated

              .moderne/context/** linguist-generated
              """,
            spec -> spec.path(".gitattributes")
          ),
          contextCsv()
        );
    }

    @Test
    void ignoresAttributeOnFollowingLine() {
        rewriteRun(
          text(
            """
              .moderne/context/**
              *.min.js linguist-generated
              """,
            """
              .moderne/context/**
              *.min.js linguist-generated

              .moderne/context/** linguist-generated
              """,
            spec -> spec.path(".gitattributes")
          ),
          contextCsv()
        );
    }

    @Test
    void replacesBlankGitattributes() {
        assertThat(UpdateGitattributes.updateGitattributesContent("\n"))
          .isEqualTo(".moderne/context/** linguist-generated\n");
    }

    @Test
    void preservesCrlfLineEndings() {
        assertThat(UpdateGitattributes.updateGitattributesContent("* text eol=lf\r\n"))
          .isEqualTo("* text eol=lf\r\n\r\n.moderne/context/** linguist-generated\r\n");
    }

    @Nested
    class NoChange {

        @Test
        void entryAlreadyPresent() {
            rewriteRun(
              text(
                """
                  * text eol=lf
                  .moderne/context/** linguist-generated
                  """,
                spec -> spec.path(".gitattributes")
              ),
              contextCsv()
            );
        }

        @Test
        void indentedEntryAlreadyPresent() {
            rewriteRun(
              text(
                """
                    .moderne/context/** linguist-generated
                  """,
                spec -> spec.path(".gitattributes")
              ),
              contextCsv()
            );
        }

        @Test
        void broaderModerneEntryAlreadyPresent() {
            rewriteRun(
              text(
                """
                  /.moderne/** linguist-generated=true
                  """,
                spec -> spec.path(".gitattributes")
              ),
              contextCsv()
            );
        }

        @Test
        void respectsUnsetLinguistGenerated() {
            rewriteRun(
              text(
                """
                  .moderne/context/** -linguist-generated
                  """,
                spec -> spec.path(".gitattributes")
              ),
              contextCsv()
            );
        }

        @Test
        void respectsLinguistGeneratedFalse() {
            rewriteRun(
              text(
                """
                  .moderne/context/** linguist-generated=false
                  """,
                spec -> spec.path(".gitattributes")
              ),
              contextCsv()
            );
        }

        @Test
        void respectsUnspecifiedLinguistGenerated() {
            rewriteRun(
              text(
                """
                  .moderne/** !linguist-generated
                  """,
                spec -> spec.path(".gitattributes")
              ),
              contextCsv()
            );
        }

        @Test
        void noContextFiles() {
            rewriteRun(
              text(
                """
                  * text eol=lf
                  """,
                spec -> spec.path(".gitattributes")
              )
            );
        }

        @Test
        void contextCsvWithoutDataRows() {
            rewriteRun(
              text(
                """
                  * text eol=lf
                  """,
                spec -> spec.path(".gitattributes")
              ),
              text(
                "# Comment\nHeader\n",
                spec -> spec.path(".moderne/context/test-mapping.csv")
              )
            );
        }
    }
}
