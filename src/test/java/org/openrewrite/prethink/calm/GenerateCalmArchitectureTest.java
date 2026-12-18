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
package org.openrewrite.prethink.calm;

import lombok.Getter;
import org.junit.jupiter.api.Test;
import org.openrewrite.*;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.prethink.table.DatabaseConnections;
import org.openrewrite.prethink.table.ProjectMetadata;
import org.openrewrite.prethink.table.ServiceEndpoints;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.text.PlainText;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.test.SourceSpecs.text;

class GenerateCalmArchitectureTest implements RewriteTest {

    /// A fake recipe that just populates the ServiceEndpoints data table.
    public static class PopulateServiceEndpoints extends Recipe {
        transient ServiceEndpoints serviceEndpoints = new ServiceEndpoints(this);

        @Getter
        final String displayName = "Populate service endpoints";

        @Getter
        final String description = "Populates ServiceEndpoints data table for testing.";

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return new TreeVisitor<Tree, ExecutionContext>() {
                @Override
                public Tree visit(Tree tree, ExecutionContext ctx) {
                    if (tree instanceof SourceFile sf &&
                      sf.getSourcePath().toString().endsWith("GreetingController.java")) {
                        // Simulate finding an endpoint
                        serviceEndpoints.insertRow(ctx, new ServiceEndpoints.Row(
                          "endpoint:com.example.GreetingController#greeting(String)",
                          sf.getSourcePath().toString(),
                          "com.example.GreetingController",
                          "greeting",
                          "GET",
                          "/greeting",
                          null,
                          null,
                          "Spring",
                          "com.example.GreetingController{name=greeting,return=String,parameters=[java.lang.String]}"
                        ));
                    }
                    return tree;
                }
            };
        }
    }

    @Test
    void generatesNothingWithNoDataTables() {
        // Without any data tables populated, the recipe creates a placeholder in cycle 1,
        // then deletes it in cycle 2 when it finds no architectural data.
        // Cycle 1: placeholder created (change)
        // Cycle 2: placeholder deleted (change)
        rewriteRun(
          spec -> spec
            .recipe(new GenerateCalmArchitecture())
            .expectedCyclesThatMakeChanges(2),
          text(
            "test content",
            spec -> spec.path("README.md")
          )
        );
    }

    @Test
    void generatesCalmWhenServiceEndpointsPopulated() {
        // Test with both recipes - PopulateServiceEndpoints populates DATA_TABLES,
        // then GenerateCalmArchitecture creates placeholder in cycle 1 and updates it in cycle 2
        // Cycle 1: placeholder created, DATA_TABLES populated by visitor
        // Cycle 2: placeholder updated with real CALM content
        rewriteRun(
          spec -> spec
            .recipes(new PopulateServiceEndpoints(), new GenerateCalmArchitecture())
            .expectedCyclesThatMakeChanges(2),
          text(
            "package com.example;\npublic class GreetingController {}",
            spec -> spec.path("src/main/java/com/example/GreetingController.java")
          ),
          text(
            null, // Generated file - expect any non-null content
            """
              {
                "nodes" : [ {
                  "unique-id" : "greeting-controller",
                  "node-type" : "service",
                  "name" : "GreetingController",
                  "description" : "REST API with endpoints: GET /greeting",
                  "interfaces" : [ {
                    "unique-id" : "greeting-controller-api",
                    "port" : 8080
                  } ]
                } ],
                "relationships" : [ ],
                "$schema" : "https://calm.finos.org/release/1.3/meta/calm.json"
              }
              """,
            spec -> spec.path(".moderne/context/calm-architecture.json")
          )
        );
    }

    @Test
    void updatesExistingCalmFileEvenWhenNoOtherRecipeMakesChangesInCycle1() {
        // Regression: when calm-architecture.json is already present in the LST (the post-
        // moderne-cli#3661 reality, where the build-time LST manifest now includes
        // .moderne/context/* files), the cycle-1 placeholder workaround in generate() is
        // skipped because the path is already in the accumulator. The visitor only runs in
        // cycle 2. If no other recipe in the pipeline makes a change in cycle 1, the
        // RecipeScheduler loop breaks after cycle 1 and the existing CALM file never gets
        // updated.
        //
        // This test mirrors the production CLI scheduler call (RunTask.java passes
        // maxCycles=3, minCycles=1) by invoking Recipe.run directly. PopulateServiceEndpoints
        // inserts a data-table row but returns the tree unchanged, contributing no
        // tree-level changes. Without the cycle-1 trigger added in getVisitor(), the
        // existing calm-architecture.json would not be updated.

        Recipe pipeline = new Recipe() {
            @Override
            public String getDisplayName() {
                return "Pipeline: producer + GenerateCalmArchitecture";
            }

            @Override
            public String getDescription() {
                return "Test pipeline.";
            }

            @Override
            public List<Recipe> getRecipeList() {
                return List.of(
                  new PopulateServiceEndpoints(),
                  new GenerateCalmArchitecture()
                );
            }
        };

        SourceFile controller = PlainText.builder()
          .text("package com.example;\npublic class GreetingController {}")
          .sourcePath(Path.of("src/main/java/com/example/GreetingController.java"))
          .build();
        SourceFile staleCalm = PlainText.builder()
          .text("{\"stale\": true}")
          .sourcePath(Path.of(".moderne/context/calm-architecture.json"))
          .build();
        var lss = new InMemoryLargeSourceSet(List.of(controller, staleCalm));

        // Match production: maxCycles=3, minCycles=1.
        RecipeRun run = pipeline.run(lss, new InMemoryExecutionContext(), 3, 1);

        SourceFile updated = run.getChangeset().getAllResults().stream()
          .filter(r -> r.getAfter() != null && ".moderne/context/calm-architecture.json".equals(r.getAfter().getSourcePath().toString()))
          .findFirst().map(Result::getAfter).orElse(null);

        assertThat(updated)
          .as("cycle 2 must run so the existing calm-architecture.json gets updated from data tables")
          .isNotNull();
        assertThat(((PlainText) updated).getText())
          .as("the stale content should have been replaced with real CALM JSON")
          .doesNotContain("\"stale\": true")
          .contains("greeting-controller");
    }

    @Test
    void debugDataTablesAccess() {
        // Test to debug how DATA_TABLES is accessed - same as above but simpler assertion
        // Cycle 1: placeholder created, DATA_TABLES populated by visitor
        // Cycle 2: placeholder updated with real CALM content
        rewriteRun(
          spec -> spec
            .recipes(new PopulateServiceEndpoints(), new GenerateCalmArchitecture())
            .expectedCyclesThatMakeChanges(2),
          text(
            "package com.example;\npublic class GreetingController {}",
            spec -> spec.path("src/main/java/com/example/GreetingController.java")
          ),
          text(
            null,
            spec -> spec
              .path(".moderne/context/calm-architecture.json")
              // Verify CALM file was created with expected content
              .after(content ->
                assertThat(content)
                  .contains("greeting-controller")
                  .contains("GET /greeting")
                  .contains("unique-id")
                  .contains("node-type")
                  .doesNotContain("uniqueId")
                  .doesNotContain("nodeType")
                  .actual())
          )
        );
    }

    /// A fake recipe that populates DatabaseConnections data table.
    public static class PopulateDatabaseConnections extends Recipe {
        transient DatabaseConnections databaseConnections = new DatabaseConnections(this);

        @Getter
        final String displayName = "Populate database connections";

        @Getter
        final String description = "Populates DatabaseConnections data table for testing.";

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return new TreeVisitor<Tree, ExecutionContext>() {
                @Override
                public Tree visit(Tree tree, ExecutionContext ctx) {
                    if (tree instanceof SourceFile sf) {
                        if (sf.getSourcePath().toString().endsWith("OrderRepository.java")) {
                            databaseConnections.insertRow(ctx, new DatabaseConnections.Row(
                              "repository:com.example.order.repository.OrderRepository",
                              sf.getSourcePath().toString(),
                              "Order",
                              "com.example.order.model.Order",
                              "com.example.order.repository.OrderRepository",
                              "Spring Data",
                              "SQL"
                            ));
                        }
                    }
                    return tree;
                }
            };
        }
    }

    /// A variant of PopulateServiceEndpoints that uses sibling packages.
    public static class PopulateServiceEndpointsInControllerPackage extends Recipe {
        transient ServiceEndpoints serviceEndpoints = new ServiceEndpoints(this);

        @Getter
        final String displayName = "Populate service endpoints in controller package";

        @Getter
        final String description = "Populates ServiceEndpoints in a controller sub-package for sibling package testing.";

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return new TreeVisitor<Tree, ExecutionContext>() {
                @Override
                public Tree visit(Tree tree, ExecutionContext ctx) {
                    if (tree instanceof SourceFile sf) {
                        if (sf.getSourcePath().toString().endsWith("OrderController.java")) {
                            serviceEndpoints.insertRow(ctx, new ServiceEndpoints.Row(
                              "endpoint:com.example.order.controller.OrderController#createOrder(OrderDto)",
                              sf.getSourcePath().toString(),
                              "com.example.order.controller.OrderController",
                              "createOrder",
                              "POST",
                              "/api/orders",
                              null,
                              null,
                              "Spring",
                              "com.example.order.controller.OrderController{name=createOrder,return=Order,parameters=[OrderDto]}"
                            ));
                        }
                    }
                    return tree;
                }
            };
        }
    }

    @Test
    void connectsDatabaseToServiceViaSiblingPackage() {
        // Controller in com.example.order.controller, Repository in com.example.order.repository
        // Parent package matching should resolve both to com.example.order base
        rewriteRun(
          spec -> spec
            .recipes(
              new PopulateServiceEndpointsInControllerPackage(),
              new PopulateDatabaseConnections(),
              new GenerateCalmArchitecture()
            )
            .expectedCyclesThatMakeChanges(2),
          text(
            "package com.example.order.controller;\npublic class OrderController {}",
            spec -> spec.path("src/main/java/com/example/order/controller/OrderController.java")
          ),
          text(
            "package com.example.order.repository;\npublic interface OrderRepository {}",
            spec -> spec.path("src/main/java/com/example/order/repository/OrderRepository.java")
          ),
          text(
            null,
            spec -> spec
              .path(".moderne/context/calm-architecture.json")
              .after(content -> assertThat(content)
                  // Service node exists
                  .contains("order-controller")
                  // Database node exists
                  .contains("order-db")
                  // Connects relationship was created via sibling package matching
                  .contains("order-controller-to-order-db")
                  .contains("\"connects\"").actual())
          )
        );
    }

    /// Stands in for a Node workspace: two sub-packages found before the root, and file-based routes.
    public static class PopulateWorkspaceFileRoutes extends Recipe {
        transient ProjectMetadata projectMetadata = new ProjectMetadata(this);
        transient ServiceEndpoints serviceEndpoints = new ServiceEndpoints(this);

        @Getter
        final String displayName = "Populate a workspace's file routes";

        @Getter
        final String description = "Populates ProjectMetadata and ServiceEndpoints for testing.";

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return new TreeVisitor<Tree, ExecutionContext>() {
                @Override
                public Tree preVisit(Tree tree, ExecutionContext ctx) {
                    stopAfterPreVisit();
                    projectMetadata.insertRow(ctx, new ProjectMetadata.Row(
                      "codegen-plugins/filters/package.json", "@acme/codegen-plugin", null,
                      "@acme/codegen-plugin", "A codegen plugin", "1.0.0", null, null));
                    projectMetadata.insertRow(ctx, new ProjectMetadata.Row(
                      "package.json", "app", null, "app", "The app", "0.1.0", null, 1));
                    for (String[] route : new String[][]{
                      {"pages/api/health.ts", "/api/health"},
                      {"pages/api/auth/[...nextauth].ts", "/api/auth/{...nextauth}"}}) {
                        serviceEndpoints.insertRow(ctx, new ServiceEndpoints.Row(
                          "endpoint:" + route[0], route[0], route[0], "handler", "ALL", route[1],
                          null, null, "Next.js", "handler"));
                    }
                    return tree;
                }
            };
        }
    }

    @Test
    void describesTheRootProjectAndGivesEveryFileRouteItsOwnId() {
        rewriteRun(
          spec -> spec
            .recipes(new PopulateWorkspaceFileRoutes(), new GenerateCalmArchitecture())
            .expectedCyclesThatMakeChanges(2),
          text("export {}", spec -> spec.path("index.ts")),
          text(
            null,
            spec -> spec
              .path(".moderne/context/calm-architecture.json")
              .after(content -> assertThat(content)
                // the root package is the system, not the first sub-package
                .contains("\"unique-id\" : \"app\"")
                .doesNotContain("codegen")
                // one service node per route file, with an id made of plain characters
                .contains("\"unique-id\" : \"pages-api-health\"")
                .contains("\"unique-id\" : \"pages-api-auth-nextauth\"")
                .contains("\"name\" : \"pages/api/health.ts\"")
                .doesNotContain("\"unique-id\" : \"ts\"")
                .actual())
          )
        );
    }

    @Test
    void rootLevelRouteFilesGetDistinctIdsAndNames() {
        List<String> files = List.of("app.py", "views.py", "server.js", "app.js");
        List<String> ids = files.stream().map(GenerateCalmArchitecture::serviceId).toList();
        assertThat(ids).containsExactly("app", "views", "server", "app");
        assertThat(files.stream().map(GenerateCalmArchitecture::serviceLabel).toList())
          .containsExactly("app.py", "views.py", "server.js", "app.js")
          .doesNotHaveDuplicates();
        // any single-extension root file is a route file, whatever its language
        for (String file : List.of("app.rb", "server.mts", "worker.cts", "main.swift")) {
            assertThat(GenerateCalmArchitecture.serviceLabel(file)).isEqualTo(file);
            assertThat(GenerateCalmArchitecture.serviceId(file)).isEqualTo(file.substring(0, file.indexOf('.')));
        }
        // a name with several dots is cut at the final extension only
        assertThat(files("api.routes.js", "server.dev.ts", "user.routes.mjs", "user.routes.js"))
          .containsExactly("api-routes", "server-dev", "user-routes", "user-routes");
        assertThat(GenerateCalmArchitecture.serviceLabel("api.routes.js")).isEqualTo("api.routes.js");
        // a Java class name is still cut at its package
        assertThat(GenerateCalmArchitecture.serviceLabel("com.acme.OrderController")).isEqualTo("OrderController");
        assertThat(GenerateCalmArchitecture.serviceId("OrderController")).isEqualTo("order-controller");
    }

    private static List<String> files(String... names) {
        return java.util.Arrays.stream(names).map(GenerateCalmArchitecture::serviceId).toList();
    }

    @Test
    void rootRouteFilesWithTheSameStemStayDistinctInTheDocument() {
        rewriteRun(
          spec -> spec
            .recipes(new PopulateRootRouteFiles(), new GenerateCalmArchitecture())
            .expectedCyclesThatMakeChanges(2),
          text("x", spec -> spec.path("app.py")),
          text(
            null,
            spec -> spec
              .path(".moderne/context/calm-architecture.json")
              .after(content -> assertThat(content)
                .contains("\"unique-id\" : \"views\"")
                .contains("\"unique-id\" : \"app-2\"")
                .contains("\"name\" : \"views.py\"")
                .contains("\"name\" : \"app.js\"")
                .doesNotContain("\"unique-id\" : \"py")
                .doesNotContain("\"unique-id\" : \"js")
                .actual())
          )
        );
    }

    @Test
    void idsHoldOnlyAsciiLettersDigitsAndHyphens() {
        assertThat(GenerateCalmArchitecture.serviceId("ÉtatController")).isEqualTo("etat-controller");
        assertThat(GenerateCalmArchitecture.serviceId("Straße"))
          .matches("[a-z0-9-]+");
    }

    @Test
    void rootProjectIsTheOneThatOwnsTheControllers() {
        ProjectMetadata.Row npm = new ProjectMetadata.Row(
          "package.json", "lint-tooling", null, null, null, null, null, null);
        ProjectMetadata.Row maven = new ProjectMetadata.Row(
          "pom.xml", "shop", null, null, null, null, null, null);
        ServiceEndpoints.Row endpoint = new ServiceEndpoints.Row(
          "e", "src/main/java/com/acme/OrderController.java", "com.acme.OrderController",
          "list", "GET", "/orders", null, null, "Spring", "list");
        assertThat(GenerateCalmArchitecture.rootProject(List.of(npm, maven), List.of(endpoint)).getArtifactId())
          .isEqualTo("shop");
        assertThat(GenerateCalmArchitecture.rootProject(List.of(maven, npm), List.of(endpoint)).getArtifactId())
          .isEqualTo("shop");
        // with nothing to tell them apart (a messaging-only app), Maven still comes before npm
        assertThat(GenerateCalmArchitecture.rootProject(List.of(npm, maven), List.of()).getArtifactId())
          .isEqualTo("shop");
        assertThat(GenerateCalmArchitecture.rootProject(List.of(maven, npm), List.of()).getArtifactId())
          .isEqualTo("shop");
    }

    @Test
    void rubyAndDotNetBuildFilesOwnTheirEndpoints() {
        ProjectMetadata.Row npm = new ProjectMetadata.Row(
          "package.json", "tooling", null, null, null, null, null, null);
        ProjectMetadata.Row gemfile = new ProjectMetadata.Row(
          "Gemfile", "sinatra-app", null, null, null, null, null, null);
        ProjectMetadata.Row csproj = new ProjectMetadata.Row(
          "Acme.Web.csproj", "dotnet-app", null, null, null, null, null, null);
        List<ServiceEndpoints.Row> ruby = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ruby.add(endpointIn("app" + i + ".rb"));
        }
        ruby.add(endpointIn("scripts/tool.js"));
        assertThat(GenerateCalmArchitecture.rootProject(List.of(npm, gemfile), ruby).getArtifactId())
          .isEqualTo("sinatra-app");
        List<ServiceEndpoints.Row> dotnet = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            dotnet.add(endpointIn("Controllers/C" + i + ".cs"));
        }
        dotnet.add(endpointIn("scripts/tool.js"));
        assertThat(GenerateCalmArchitecture.rootProject(List.of(npm, csproj), dotnet).getArtifactId())
          .isEqualTo("dotnet-app");
    }

    private static ServiceEndpoints.Row endpointIn(String path) {
        return new ServiceEndpoints.Row("e:" + path, path, path, "h", "GET", "/", null, null, "x", "h");
    }

    @Test
    void buildFilesOfUnknownKindOwnNothing() {
        ProjectMetadata.Row maven = new ProjectMetadata.Row(
          "pom.xml", "shop", null, null, null, null, null, null);
        ServiceEndpoints.Row endpoint = new ServiceEndpoints.Row(
          "e", "src/main/java/com/acme/OrderController.java", "com.acme.OrderController",
          "list", "GET", "/orders", null, null, "Spring", "list");
        for (String other : List.of("Makefile", "Acme.proj")) {
            ProjectMetadata.Row unknown = new ProjectMetadata.Row(
              other, "a-" + other, null, null, null, null, null, null);
            assertThat(GenerateCalmArchitecture.rootProject(List.of(unknown, maven), List.of(endpoint)).getArtifactId())
              .isEqualTo("shop");
            assertThat(GenerateCalmArchitecture.rootProject(List.of(maven, unknown), List.of(endpoint)).getArtifactId())
              .isEqualTo("shop");
        }
    }

    /// Two root-level route files that share a stem.
    public static class PopulateRootRouteFiles extends Recipe {
        transient ServiceEndpoints serviceEndpoints = new ServiceEndpoints(this);

        @Getter
        final String displayName = "Populate root route files";

        @Getter
        final String description = "Populates ServiceEndpoints for testing.";

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return new TreeVisitor<Tree, ExecutionContext>() {
                @Override
                public Tree preVisit(Tree tree, ExecutionContext ctx) {
                    stopAfterPreVisit();
                    for (String file : new String[]{"app.py", "views.py", "app.js"}) {
                        serviceEndpoints.insertRow(ctx, new ServiceEndpoints.Row(
                          "endpoint:" + file, file, file, "handler", "GET", "/", null, null, "Flask", "handler"));
                    }
                    return tree;
                }
            };
        }
    }
}
