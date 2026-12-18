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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.prethink.Prethink;
import org.openrewrite.prethink.table.*;
import org.openrewrite.text.PlainText;

import java.nio.file.Path;
import java.text.Normalizer;
import java.util.*;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.openrewrite.prethink.Prethink.CONTEXT_DIR;

/**
 * Recipe that generates a FINOS CALM architecture JSON file from discovered
 * service endpoints, database connections, external service calls, and messaging connections.
 * <p>
 * This recipe reads from DATA_TABLES in its visitor phase, after all architectural
 * discovery recipes have populated their data tables.
 */
@Value
@EqualsAndHashCode(callSuper = false)
public class GenerateCalmArchitecture extends ScanningRecipe<GenerateCalmArchitecture.Accumulator> {

    private static final String CALM_FILENAME = "calm-architecture.json";
    private static final String CALM_SCHEMA = "https://calm.finos.org/release/1.3/meta/calm.json";

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .setDefaultPropertyInclusion(JsonInclude.Include.NON_NULL);

    String displayName = "Generate [CALM](https://calm.finos.org/) architecture";

    String description = "Generate a FINOS CALM (Common Architecture Language Model) JSON file " +
            "from discovered service endpoints, database connections, external service calls, " +
            "and messaging connections.\n\n" +
            "This recipe is not meant to be run on its own. It only reads data tables that other " +
            "Prethink discovery recipes populate first, so it produces nothing useful in isolation. " +
            "Run it as part of a composite such as `org.openrewrite.prethink.UpdatePrethinkContext`.";


    @Override
    public boolean causesAnotherCycle() {
        return true;
    }

    @Value
    public static class Accumulator {
        Set<Path> existingContextPaths;
    }

    @Override
    public Accumulator getInitialValue(ExecutionContext ctx) {
        debug("[CALM DEBUG] getInitialValue() called, cycle=" + ctx.getCycle());
        return new Accumulator(new HashSet<>());
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Accumulator acc) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof SourceFile) {
                    SourceFile sf = (SourceFile) tree;
                    Path path = sf.getSourcePath();
                    if (path.startsWith(CONTEXT_DIR)) {
                        acc.existingContextPaths.add(path);
                    }
                }
                return tree;
            }
        };
    }

    @SuppressWarnings("unused")
    private static void debug(String message) {
        // Debug logging - uncomment for troubleshooting
        // System.err.println(message);
    }

    @Override
    public Collection<SourceFile> generate(Accumulator acc, ExecutionContext ctx) {
        debug("[CALM DEBUG] generate() called, cycle=" + ctx.getCycle());

        Path calmPath = CONTEXT_DIR.resolve(CALM_FILENAME);

        if (ctx.getCycle() == 1) {
            // In cycle 1, DATA_TABLES won't be populated yet (rows are inserted in visitor phase).
            // Generate a placeholder to trigger cycle 2.
            if (!acc.existingContextPaths.contains(calmPath)) {
                debug("[CALM DEBUG] cycle 1: generating placeholder to trigger cycle 2");
                PlainText placeholder = PlainText.builder()
                        .text("{}")
                        .sourcePath(calmPath)
                        .build();
                return singletonList(placeholder);
            }
        } else {
            // Cycle 2+: DATA_TABLES should be populated from cycle 1 visitors
            if (!acc.existingContextPaths.contains(calmPath)) {
                String content = generateCalmJsonFromDataTables(ctx);
                if (content != null) {
                    debug("[CALM DEBUG] cycle 2+: generating CALM file at " + calmPath);
                    PlainText calmFile = PlainText.builder()
                            .text(content)
                            .sourcePath(calmPath)
                            .build();
                    return singletonList(calmFile);
                }
                debug("[CALM DEBUG] cycle 2+: no data, not generating CALM file");
            }
        }

        return emptyList();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                // Cycle 1: data tables aren't populated yet, but we need cycle 2 to run so the
                // existing calm-architecture.json gets updated. The placeholder workaround in
                // generate() only fires when the file is absent from the LST; once #3661 made
                // .moderne/context/* files visible in the LST, that workaround stops triggering
                // cycle 2 for repos that already have the file. Request another cycle here so
                // the scheduler doesn't terminate the loop after cycle 1.
                if (ctx.getCycle() == 1) {
                    ctx.putMessage(Prethink.CYCLE_TRIGGER, true);
                    return tree;
                }
                // Only process in cycle 2 when DATA_TABLES is populated from cycle 1 visitors.
                // Don't process in later cycles to avoid infinite loop.
                if (ctx.getCycle() != 2) {
                    return tree;
                }
                if (tree instanceof PlainText) {
                    PlainText pt = (PlainText) tree;
                    Path path = pt.getSourcePath();

                    if (path.equals(CONTEXT_DIR.resolve(CALM_FILENAME))) {
                        debug("[CALM DEBUG] visitor processing CALM file, cycle=" + ctx.getCycle());
                        String newContent = generateCalmJsonFromDataTables(ctx);

                        // No architectural data - delete the placeholder file
                        if (newContent == null) {
                            debug("[CALM DEBUG] no content, deleting placeholder");
                            return null;
                        }

                        // Update with new content if different
                        if (!newContent.equals(pt.getText())) {
                            debug("[CALM DEBUG] updating CALM file with content");
                            return pt.withText(newContent);
                        }
                    }
                }
                return tree;
            }
        };
    }

    private <T> List<T> getTableRows(DataTableStore store, Class<? extends DataTable<T>> tableClass) {
        List<T> result = new ArrayList<>();
        for (DataTable<?> dt : store.getDataTables()) {
            if (dt.getClass().getName().equals(tableClass.getName())) {
                store.getRows(tableClass, dt.getGroup()).forEach(result::add);
            }
        }
        return result;
    }

    private @Nullable String generateCalmJsonFromDataTables(ExecutionContext ctx) {
        DataTableStore store = DataTableExecutionContextView.view(ctx).getDataTableStore();

        debug("[CALM DEBUG] store tables: " + store.getDataTables().size());
        for (DataTable<?> dt : store.getDataTables()) {
            debug("[CALM DEBUG]   table: " + dt.getClass().getName());
        }

        if (store.getDataTables().isEmpty()) {
            debug("[CALM DEBUG] returning null - store empty");
            return null;
        }

        List<ServiceEndpoints.Row> endpoints = getTableRows(store, ServiceEndpoints.class);
        List<DatabaseConnections.Row> databases = getTableRows(store, DatabaseConnections.class);
        List<ExternalServiceCalls.Row> externalCalls = getTableRows(store, ExternalServiceCalls.class);
        List<MessagingConnections.Row> messaging = getTableRows(store, MessagingConnections.class);
        List<CalmRelationships.Row> methodCalls = getTableRows(store, CalmRelationships.class);
        debug("[CALM DEBUG] endpoints: " + endpoints.size() + ", databases: " + databases.size() +
              ", externalCalls: " + externalCalls.size() + ", messaging: " + messaging.size() +
              ", methodCalls: " + methodCalls.size());

        // Don't generate empty architecture files
        if (endpoints.isEmpty() && databases.isEmpty() && externalCalls.isEmpty() &&
            messaging.isEmpty() && methodCalls.isEmpty()) {
            return null;
        }

        CalmBuilder builder = new CalmBuilder(store);
        builder.addSystemNode(endpoints);
        builder.addServiceNodes(endpoints);
        builder.addDataAssetNodes();
        builder.addWebClientNode();
        builder.addDatabaseNodes(databases);
        builder.addExternalServiceNodes(externalCalls);
        builder.addMessagingNodes(messaging);
        builder.addMethodCallRelationships(methodCalls);
        builder.addComposedOfRelationships();

        try {
            return OBJECT_MAPPER.writeValueAsString(builder.build());
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static final Set<String> LEAF_PACKAGE_SEGMENTS = new HashSet<>(Arrays.asList(
            "controller", "rest", "api", "web",
            "service", "services",
            "repository", "repositories", "dao",
            "model", "domain", "entity", "entities",
            "dto", "dtos",
            "config", "configuration",
            "client", "clients", "feign",
            "messaging", "listener", "listeners",
            "producer", "consumer", "event", "events"
    ));

    private class CalmBuilder {
        private final List<CalmNode> nodes = new ArrayList<>();
        private final List<CalmRelationship> relationships = new ArrayList<>();
        private final Set<String> seenRelationshipIds = new HashSet<>();
        private final Set<String> usedNodeIds = new HashSet<>();
        private final Map<String, String> serviceClassToId = new HashMap<>();
        private final Map<String, String> repositoryClassToNodeId = new HashMap<>();
        private final Map<String, String> externalClientClassToNodeId = new HashMap<>();
        private final Map<String, String> messagingClassToNodeId = new HashMap<>();
        private final List<String> serviceNodeIds = new ArrayList<>();
        private final Map<String, String> aiDescriptionsByClass = new HashMap<>();
        private final Map<String, String> classToEntityId = new HashMap<>();
        private final Map<String, DataAssets.Row> dataAssetById = new LinkedHashMap<>();
        private final List<DataAssets.Row> dataAssets;
        private final List<ProjectMetadata.Row> projectMetadata;
        private final List<SecurityConfiguration.Row> securityConfigs;
        private final String serverProtocol;
        private final int serverPort;
        private String systemNodeId;

        CalmBuilder(DataTableStore store) {
            List<ServerConfiguration.Row> serverConfigs = getTableRows(store, ServerConfiguration.class);
            this.dataAssets = getTableRows(store, DataAssets.class);
            this.projectMetadata = getTableRows(store, ProjectMetadata.class);
            this.securityConfigs = getTableRows(store, SecurityConfiguration.class);

            List<ClassDescriptions.Row> classDescriptions = getTableRows(store, ClassDescriptions.class);
            for (ClassDescriptions.Row row : classDescriptions) {
                aiDescriptionsByClass.put(row.getClassName(), row.getDescription());
            }

            if (!serverConfigs.isEmpty()) {
                ServerConfiguration.Row config = serverConfigs.get(0);
                this.serverProtocol = config.getProtocol();
                this.serverPort = config.getPort();
            } else {
                this.serverProtocol = "HTTP";
                this.serverPort = 8080;
            }

            // Build class-to-entityId registry from all entity discovery tables
            buildClassToEntityRegistry(store);

            // Register @Service/@Component classes in the entity registry for method-call resolution.
            // Do NOT add to serviceClassToId — that's for controller classes that have actual nodes.
            List<ServiceComponents.Row> serviceComponents = getTableRows(store, ServiceComponents.class);
            for (ServiceComponents.Row row : serviceComponents) {
                classToEntityId.put(row.getClassName(), row.getEntityId());
            }
        }

        private void buildClassToEntityRegistry(DataTableStore store) {
            // ServiceEndpoints
            List<ServiceEndpoints.Row> endpoints = getTableRows(store, ServiceEndpoints.class);
            for (ServiceEndpoints.Row row : endpoints) {
                if (row.getServiceClass() != null) {
                    classToEntityId.put(row.getServiceClass(), row.getEntityId());
                }
            }

            // DatabaseConnections
            List<DatabaseConnections.Row> databases = getTableRows(store, DatabaseConnections.class);
            for (DatabaseConnections.Row row : databases) {
                if (row.getRepositoryClass() != null) {
                    classToEntityId.put(row.getRepositoryClass(), row.getEntityId());
                }
                if (row.getEntityClass() != null && !classToEntityId.containsKey(row.getEntityClass())) {
                    classToEntityId.put(row.getEntityClass(), row.getEntityId());
                }
            }

            // ExternalServiceCalls
            List<ExternalServiceCalls.Row> externalCalls = getTableRows(store, ExternalServiceCalls.class);
            for (ExternalServiceCalls.Row row : externalCalls) {
                if (row.getClientClass() != null) {
                    classToEntityId.put(row.getClientClass(), row.getEntityId());
                }
            }

            // MessagingConnections
            List<MessagingConnections.Row> messaging = getTableRows(store, MessagingConnections.class);
            for (MessagingConnections.Row row : messaging) {
                if (row.getClassName() != null) {
                    classToEntityId.put(row.getClassName(), row.getEntityId());
                }
            }
        }

        private void addRelationship(CalmRelationship relationship) {
            if (seenRelationshipIds.add(relationship.getUniqueId())) {
                relationships.add(relationship);
            }
        }

        private void addNode(CalmNode node) {
            if (usedNodeIds.add(node.getUniqueId())) {
                nodes.add(node);
            }
        }

        void addSystemNode(List<ServiceEndpoints.Row> endpoints) {
            if (projectMetadata.isEmpty()) {
                return;
            }
            ProjectMetadata.Row project = rootProject(projectMetadata, endpoints);
            systemNodeId = toKebabCase(project.getArtifactId());

            String systemName = project.getName() != null ? project.getName() : project.getArtifactId();
            String systemDescription = project.getDescription() != null ? project.getDescription() :
                    "System containing " + project.getArtifactId() + " services";

            addNode(new CalmNode(systemNodeId, "system", systemName, systemDescription, null));
        }

        private String uniqueNodeId(String id) {
            String candidate = id;
            for (int n = 2; usedNodeIds.contains(candidate); n++) {
                candidate = id + "-" + n;
            }
            return candidate;
        }

        void addServiceNodes(List<ServiceEndpoints.Row> endpoints) {
            Map<String, List<ServiceEndpoints.Row>> endpointsByClass = new LinkedHashMap<>();
            for (ServiceEndpoints.Row endpoint : endpoints) {
                if (endpoint != null && endpoint.getServiceClass() != null) {
                    endpointsByClass.computeIfAbsent(endpoint.getServiceClass(), k -> new ArrayList<>()).add(endpoint);
                }
            }

            for (Map.Entry<String, List<ServiceEndpoints.Row>> entry : endpointsByClass.entrySet()) {
                String serviceClass = entry.getKey();
                List<ServiceEndpoints.Row> classEndpoints = entry.getValue();
                if (classEndpoints == null || classEndpoints.isEmpty()) {
                    continue;
                }
                String simpleName = serviceLabel(serviceClass);
                String nodeId = uniqueNodeId(serviceId(serviceClass));
                serviceClassToId.put(serviceClass, nodeId);

                List<CalmInterface> interfaces = singletonList(new CalmInterface(nodeId + "-api", serverPort));
                String description = buildServiceDescription(serviceClass, classEndpoints);

                addNode(new CalmNode(nodeId, "service", simpleName, description, interfaces));
                serviceNodeIds.add(nodeId);
            }
        }

        private String buildServiceDescription(String serviceClass, List<ServiceEndpoints.Row> classEndpoints) {
            String aiDescription = aiDescriptionsByClass.get(serviceClass);
            if (StringUtils.isNotEmpty(aiDescription)) {
                return aiDescription;
            }
            StringBuilder sb = new StringBuilder("REST API with endpoints: ");
            int count = 0;
            for (ServiceEndpoints.Row ep : classEndpoints) {
                if (count > 0) {
                    sb.append(", ");
                }
                sb.append(ep.getHttpMethod()).append(" ").append(ep.getPath());
                if (++count >= 5) {
                    sb.append(" and ").append(classEndpoints.size() - 5).append(" more");
                    break;
                }
            }
            return sb.toString();
        }

        void addDataAssetNodes() {
            for (DataAssets.Row asset : dataAssets) {
                String nodeId = toKebabCase(asset.getSimpleName()) + "-data";
                dataAssetById.putIfAbsent(nodeId, asset);
            }
        }

        void addWebClientNode() {
            boolean hasCorsConfig = securityConfigs.stream()
                    .anyMatch(sc -> "CORS".equals(sc.getConfigurationType()));
            if (!hasCorsConfig || serviceNodeIds.isEmpty()) {
                return;
            }

            String webClientNodeId = "web-client";
            String origins = securityConfigs.stream()
                    .filter(sc -> "CORS".equals(sc.getConfigurationType()) && sc.getAllowedOrigins() != null)
                    .map(SecurityConfiguration.Row::getAllowedOrigins)
                    .findFirst()
                    .orElse("configured origins");

            addNode(new CalmNode(webClientNodeId, "webclient", "Web Client",
                    "Web application client accessing the API from " + origins, null));

            String primaryServiceId = serviceNodeIds.get(0);
            addRelationship(new CalmRelationship(
                    webClientNodeId + "-interacts-" + primaryServiceId,
                    new CalmRelationshipType(
                            null,
                            null,
                            new CalmRelationshipType.Interacts(webClientNodeId, singletonList(primaryServiceId))
                    ),
                    serverProtocol
            ));
        }

        void addDatabaseNodes(List<DatabaseConnections.Row> databases) {
            Set<String> seen = new HashSet<>();
            for (DatabaseConnections.Row db : databases) {
                String nodeId = toKebabCase(db.getEntityName()) + "-db";
                if (!seen.add(nodeId)) {
                    // Still track the mapping even for duplicates
                    if (db.getRepositoryClass() != null) {
                        repositoryClassToNodeId.put(db.getRepositoryClass(), nodeId);
                    }
                    continue;
                }

                // Track repository class to node ID for relationship resolution
                if (db.getRepositoryClass() != null) {
                    repositoryClassToNodeId.put(db.getRepositoryClass(), nodeId);
                }

                String dbType = db.getDatabaseType() != null ? db.getDatabaseType() : "SQL";
                addNode(new CalmNode(nodeId, "database", db.getEntityName() + " Store",
                        dbType + " database for " + db.getEntityName() + " data", null));

                String serviceId = findServiceForClass(db.getRepositoryClass());
                if (serviceId == null) {
                    serviceId = findServiceInSamePackage(db.getRepositoryClass());
                }
                if (serviceId == null && db.getEntityClass() != null) {
                    serviceId = findServiceInSamePackage(db.getEntityClass());
                }
                if (serviceId != null) {
                    addRelationship(new CalmRelationship(
                            serviceId + "-to-" + nodeId,
                            new CalmRelationshipType(
                                    null,
                                    new CalmRelationshipType.Connects(
                                            new CalmNodeInterface(serviceId, null),
                                            new CalmNodeInterface(nodeId, null)
                                    ),
                                    null
                            ),
                            "JDBC"
                    ));
                }
            }
        }

        void addExternalServiceNodes(List<ExternalServiceCalls.Row> externalCalls) {
            Set<String> seen = new HashSet<>();
            for (ExternalServiceCalls.Row ext : externalCalls) {
                String nodeId = toKebabCase(ext.getTargetService());

                // Track client class to external service node ID for relationship resolution
                if (ext.getClientClass() != null) {
                    externalClientClassToNodeId.put(ext.getClientClass(), nodeId);
                }

                if (!seen.add(nodeId)) {
                    continue;
                }

                addNode(new CalmNode(nodeId, "service", ext.getTargetService(),
                        "External " + ext.getClientType() + " service", null));

                String callerServiceId = findServiceForClass(ext.getClientClass());
                if (callerServiceId == null) {
                    callerServiceId = findServiceInSamePackage(ext.getClientClass());
                }
                if (callerServiceId != null) {
                    String protocol = ext.getProtocol() != null ? ext.getProtocol() : "HTTPS";
                    addRelationship(new CalmRelationship(
                            callerServiceId + "-to-" + nodeId,
                            new CalmRelationshipType(
                                    null,
                                    new CalmRelationshipType.Connects(
                                            new CalmNodeInterface(callerServiceId, null),
                                            new CalmNodeInterface(nodeId, null)
                                    ),
                                    null
                            ),
                            protocol
                    ));
                }
            }
        }

        void addMessagingNodes(List<MessagingConnections.Row> messaging) {
            Map<String, String> destinationToNodeId = new HashMap<>();
            for (MessagingConnections.Row msg : messaging) {
                String nodeId = toKebabCase(msg.getDestination()) + "-" + msg.getMessagingType().toLowerCase().replace(" ", "-");
                if (!destinationToNodeId.containsKey(msg.getDestination())) {
                    destinationToNodeId.put(msg.getDestination(), nodeId);
                    addNode(new CalmNode(nodeId, "network", msg.getDestination(),
                            msg.getMessagingType() + " " + ("consumer".equals(msg.getRole()) ? "topic/queue" : "destination"), null));
                }

                // Track messaging class to node ID for relationship resolution
                if (msg.getClassName() != null) {
                    messagingClassToNodeId.put(msg.getClassName(), destinationToNodeId.get(msg.getDestination()));
                }

                String serviceId = findServiceForClass(msg.getClassName());
                if (serviceId == null) {
                    serviceId = findServiceInSamePackage(msg.getClassName());
                }
                if (serviceId != null) {
                    String msgNodeId = destinationToNodeId.get(msg.getDestination());
                    String protocol = msg.getMessagingType().contains("Kafka") ? "TCP" : "AMQP";

                    if ("producer".equals(msg.getRole())) {
                        addRelationship(new CalmRelationship(
                                serviceId + "-publishes-to-" + msgNodeId,
                                new CalmRelationshipType(
                                        null,
                                        new CalmRelationshipType.Connects(
                                                new CalmNodeInterface(serviceId, null),
                                                new CalmNodeInterface(msgNodeId, null)
                                        ),
                                        null
                                ),
                                protocol
                        ));
                    } else {
                        addRelationship(new CalmRelationship(
                                msgNodeId + "-consumed-by-" + serviceId,
                                new CalmRelationshipType(
                                        null,
                                        new CalmRelationshipType.Connects(
                                                new CalmNodeInterface(msgNodeId, null),
                                                new CalmNodeInterface(serviceId, null)
                                        ),
                                        null
                                ),
                                protocol
                        ));
                    }
                }
            }
        }

        void addMethodCallRelationships(List<CalmRelationships.Row> methodCalls) {
            // Track unique relationships to avoid duplicates
            Set<String> seenMethodRelationships = new HashSet<>();

            for (CalmRelationships.Row call : methodCalls) {
                // Look up entity IDs from the registry (CalmRelationships may have null IDs
                // since data tables are only persisted from cycle 1)
                String callerEntityId = classToEntityId.get(call.getFromClass());
                String calledEntityId = classToEntityId.get(call.getToClass());

                if (callerEntityId != null && calledEntityId != null && !callerEntityId.equals(calledEntityId)) {
                    // Create a unique key for this relationship
                    String relationshipKey = callerEntityId + "->" + calledEntityId;
                    if (seenMethodRelationships.add(relationshipKey)) {
                        // Get node IDs for both entities
                        String fromNodeId = findNodeIdForEntityId(callerEntityId);
                        String toNodeId = findNodeIdForEntityId(calledEntityId);

                        if (fromNodeId != null && toNodeId != null) {
                            addRelationship(new CalmRelationship(
                                    fromNodeId + "-calls-" + toNodeId,
                                    new CalmRelationshipType(
                                            null,
                                            null,
                                            new CalmRelationshipType.Interacts(fromNodeId, singletonList(toNodeId))
                                    ),
                                    null
                            ));
                        }
                    }
                } else if (callerEntityId != null && calledEntityId == null) {
                    // Caller is an entity, callee is a regular class
                    // This might represent calls to utilities, data classes, etc.
                    // We can track these for data flow analysis
                    String toClass = call.getToClass();
                    if (toClass != null && isDataClass(toClass)) {
                        String fromNodeId = findNodeIdForEntityId(callerEntityId);
                        String dataNodeId = toKebabCase(toClass.substring(toClass.lastIndexOf('.') + 1)) + "-data";

                        // Check if we have a data asset node for this class
                        if (fromNodeId != null && hasDataAssetNode(dataNodeId)) {
                            String relationshipKey = callerEntityId + "->" + toClass;
                            if (seenMethodRelationships.add(relationshipKey)) {
                                addRelationship(new CalmRelationship(
                                        fromNodeId + "-uses-" + dataNodeId,
                                        new CalmRelationshipType(
                                                null,
                                                null,
                                                new CalmRelationshipType.Interacts(fromNodeId, singletonList(dataNodeId))
                                        ),
                                        null
                                ));
                            }
                        }
                    }
                }
            }
        }

        private @Nullable String findNodeIdForEntityId(String entityId) {
            // Entity IDs have format "type:className" or "type:className#method"
            // We need to map this to the node ID we created
            String className = extractClassNameFromEntityId(entityId);
            if (className == null) {
                return null;
            }

            if (entityId.startsWith("endpoint:")) {
                return serviceClassToId.get(className);
            } else if (entityId.startsWith("repository:") || entityId.startsWith("entity:")) {
                return repositoryClassToNodeId.get(className);
            } else if (entityId.startsWith("external:")) {
                return externalClientClassToNodeId.get(className);
            } else if (entityId.startsWith("messaging:")) {
                return messagingClassToNodeId.get(className);
            } else if (entityId.startsWith("service:")) {
                // @Service/@Component classes — find a controller in the same base package
                String nodeId = serviceClassToId.get(className);
                if (nodeId != null) {
                    return nodeId;
                }
                return findServiceInSamePackage(className);
            }
            return null;
        }

        private @Nullable String extractClassNameFromEntityId(String entityId) {
            int colonIdx = entityId.indexOf(':');
            if (colonIdx < 0) {
                return null;
            }
            String rest = entityId.substring(colonIdx + 1);
            // Remove method signature if present
            int hashIdx = rest.indexOf('#');
            return hashIdx >= 0 ? rest.substring(0, hashIdx) : rest;
        }

        private boolean isDataClass(String className) {
            // Check if this class looks like a data class (DTO, entity, record, etc.)
            String simpleName = className.substring(className.lastIndexOf('.') + 1);
            return simpleName.endsWith("DTO") || simpleName.endsWith("Entity") ||
                   simpleName.endsWith("Request") || simpleName.endsWith("Response") ||
                   simpleName.endsWith("Model") || simpleName.endsWith("Record") ||
                   // Also check if it's in our data assets
                   dataAssets.stream().anyMatch(da -> da.getClassName().equals(className));
        }

        private boolean hasDataAssetNode(String nodeId) {
            return dataAssetById.containsKey(nodeId);
        }

        void addComposedOfRelationships() {
            if (systemNodeId == null || serviceNodeIds.isEmpty()) {
                return;
            }
            addRelationship(new CalmRelationship(
                    systemNodeId + "-composed-of-services",
                    new CalmRelationshipType(
                            new CalmRelationshipType.ComposedOf(systemNodeId, new ArrayList<>(serviceNodeIds)),
                            null,
                            null
                    ),
                    null
            ));
        }

        private @Nullable String findServiceForClass(@Nullable String className) {
            return className == null ? null : serviceClassToId.get(className);
        }

        private @Nullable String findServiceInSamePackage(@Nullable String className) {
            if (className == null) {
                return null;
            }
            String basePackage = getBasePackage(className);
            return serviceClassToId.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .filter(e -> getBasePackage(e.getKey()).equals(basePackage))
                    .map(Map.Entry::getValue)
                    .findFirst()
                    .orElse(null);
        }

        private String getBasePackage(String fqcn) {
            String pkg = fqcn.contains(".") ? fqcn.substring(0, fqcn.lastIndexOf('.')) : "";
            int lastDot = pkg.lastIndexOf('.');
            if (lastDot > 0) {
                String leaf = pkg.substring(lastDot + 1);
                if (LEAF_PACKAGE_SEGMENTS.contains(leaf)) {
                    return pkg.substring(0, lastDot);
                }
            }
            return pkg;
        }

        CalmDocument build() {
            // Collect all node IDs referenced by relationships
            Set<String> referencedIds = new HashSet<>();
            for (CalmRelationship rel : relationships) {
                collectReferencedNodeIds(rel, referencedIds);
            }

            // Emit only data-asset nodes that are referenced by a relationship
            List<CalmNode> allNodes = new ArrayList<>(nodes);
            for (Map.Entry<String, DataAssets.Row> entry : dataAssetById.entrySet()) {
                if (referencedIds.contains(entry.getKey())) {
                    DataAssets.Row asset = entry.getValue();
                    String description = asset.getDescription() != null ? asset.getDescription() :
                            asset.getAssetType() + " " + asset.getSimpleName();
                    allNodes.add(new CalmNode(entry.getKey(), "data-asset", asset.getSimpleName(),
                            description, null));
                }
            }

            // Sort for deterministic output across runs
            allNodes.sort(Comparator.comparing(CalmNode::getUniqueId));
            List<CalmRelationship> sortedRelationships = new ArrayList<>(relationships);
            sortedRelationships.sort(Comparator.comparing(CalmRelationship::getUniqueId));

            return new CalmDocument(CALM_SCHEMA, allNodes, sortedRelationships);
        }

        private void collectReferencedNodeIds(CalmRelationship rel, Set<String> ids) {
            CalmRelationshipType type = rel.getRelationshipType();
            if (type.getConnects() != null) {
                ids.add(type.getConnects().getSource().getNode());
                ids.add(type.getConnects().getDestination().getNode());
            }
            if (type.getComposedOf() != null) {
                ids.add(type.getComposedOf().getContainer());
                ids.addAll(type.getComposedOf().getNodes());
            }
            if (type.getInteracts() != null) {
                ids.add(type.getInteracts().getActor());
                ids.addAll(type.getInteracts().getNodes());
            }
        }
    }

    /**
     * The project the architecture describes. The one nearest the repository root, so a workspace
     * is described by its root package rather than whichever sub-package was read first. Among
     * projects at the same depth, the one that owns the most endpoints wins (a build file owns the
     * endpoints under its directory written in its language, so a Maven app beats the npm package
     * that only carries its frontend tooling; a build file of a kind not listed owns nothing). Still
     * tied, Maven and Gradle come before every other build tool, then the one declaring more
     * modules, then the path, so the choice does not depend on the order the rows were read.
     */
    static ProjectMetadata.Row rootProject(List<ProjectMetadata.Row> projects, List<ServiceEndpoints.Row> endpoints) {
        return projects.stream()
                .min(Comparator
                        .comparingInt((ProjectMetadata.Row p) -> depth(p.getSourcePath()))
                        .thenComparing(p -> -ownedEndpoints(p, endpoints))
                        .thenComparing(GenerateCalmArchitecture::buildToolRank)
                        .thenComparing(p -> -(p.getModuleCount() == null ? 0 : p.getModuleCount()))
                        .thenComparing(p -> p.getSourcePath() == null ? "" : p.getSourcePath()))
                .orElseThrow(IllegalArgumentException::new);
    }

    private static long ownedEndpoints(ProjectMetadata.Row project, List<ServiceEndpoints.Row> endpoints) {
        String buildFile = project.getSourcePath() == null ? "" : project.getSourcePath().replace('\\', '/');
        int slash = buildFile.lastIndexOf('/');
        String dir = slash < 0 ? "" : buildFile.substring(0, slash + 1);
        String language = languageOfBuildFile(buildFile.substring(slash + 1));
        return endpoints.stream()
                .filter(e -> e != null && e.getSourcePath() != null)
                .filter(e -> {
                    String path = e.getSourcePath().replace('\\', '/');
                    String endpointLanguage = languageOfSource(path);
                    // a build file or source file of a kind not listed owns nothing
                    return path.startsWith(dir) && !language.isEmpty() && language.equals(endpointLanguage);
                })
                .count();
    }

    private static int buildToolRank(ProjectMetadata.Row project) {
        String path = project.getSourcePath() == null ? "" : project.getSourcePath().replace('\\', '/');
        return "jvm".equals(languageOfBuildFile(path.substring(path.lastIndexOf('/') + 1))) ? 0 : 1;
    }

    private static String languageOfBuildFile(String name) {
        if (name.endsWith(".csproj")) {
            return "cs";
        }
        switch (name) {
            case "pom.xml":
            case "build.gradle":
            case "build.gradle.kts":
                return "jvm";
            case "package.json":
                return "js";
            case "pyproject.toml":
            case "setup.py":
            case "requirements.txt":
                return "py";
            case "go.mod":
                return "go";
            case "Gemfile":
                return "rb";
            case "composer.json":
                return "php";
            case "Cargo.toml":
                return "rs";
            default:
                return "";
        }
    }

    private static String languageOfSource(String path) {
        String ext = path.substring(path.lastIndexOf('.') + 1);
        switch (ext) {
            case "java":
            case "kt":
            case "scala":
            case "groovy":
                return "jvm";
            case "js":
            case "jsx":
            case "mjs":
            case "cjs":
            case "mts":
            case "cts":
            case "ts":
            case "tsx":
                return "js";
            case "py":
                return "py";
            case "rb":
                return "rb";
            case "cs":
                return "cs";
            case "php":
                return "php";
            case "rs":
                return "rs";
            case "go":
                return "go";
            default:
                return "";
        }
    }

    private static int depth(@Nullable String path) {
        if (path == null) {
            return Integer.MAX_VALUE;
        }
        int depth = 0;
        for (char c : path.toCharArray()) {
            if (c == '/' || c == '\\') {
                depth++;
            }
        }
        return depth;
    }

    /**
     * A service's display name. Java and similar languages name the class; file-routed frameworks
     * (Next.js) name the route file, and cutting that at its last dot would leave only the extension.
     */
    static String serviceLabel(String serviceClass) {
        if (serviceClass.indexOf('/') >= 0 || serviceClass.indexOf('\\') >= 0 || isRootRouteFile(serviceClass)) {
            return serviceClass.replace('\\', '/');
        }
        return serviceClass.substring(serviceClass.lastIndexOf('.') + 1);
    }

    /**
     * A file at the repository root, such as {@code app.py} or {@code api.routes.js}: Flask, Express,
     * Sinatra and Go name a service by its file. Any final extension counts, so no language list is
     * needed; a Java class name has no lower-case segment after its last dot.
     */
    private static boolean isRootRouteFile(String serviceClass) {
        int dot = serviceClass.lastIndexOf('.');
        return dot > 0 && dot < serviceClass.length() - 1 && Character.isLowerCase(serviceClass.charAt(dot + 1));
    }

    /** The id of a service node: plain ASCII letters, digits and hyphens, from the label without its extension. */
    static String serviceId(String serviceClass) {
        return toKebabCase(withoutRouteFileExtension(serviceLabel(serviceClass)));
    }

    private static String withoutRouteFileExtension(String label) {
        int slash = label.lastIndexOf('/');
        int dot = label.lastIndexOf('.');
        boolean isFile = slash >= 0 ? dot > slash : isRootRouteFile(label);
        return isFile ? label.substring(0, dot) : label;
    }

    private static String toKebabCase(@Nullable String input) {
        if (input == null) {
            return "unknown";
        }
        // Fold accents (É to E) so non-ASCII letters never reach an id; what has no ASCII form separates words.
        String folded = Normalizer.normalize(input, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < folded.length(); i++) {
            char c = folded.charAt(i);
            if (c < 128 && Character.isUpperCase(c)) {
                if (i > 0 && result.length() > 0 && result.charAt(result.length() - 1) != '-') {
                    result.append('-');
                }
                result.append(Character.toLowerCase(c));
            } else if (c < 128 && Character.isLetterOrDigit(c)) {
                result.append(c);
            } else if (result.length() > 0 && result.charAt(result.length() - 1) != '-') {
                // Anything else (spaces, '@', '/', '?', ':') separates words. An id may only hold
                // plain characters, or diagram renderers cannot parse it.
                result.append('-');
            }
        }
        int end = result.length();
        while (end > 0 && result.charAt(end - 1) == '-') {
            end--;
        }
        return end == 0 ? "unknown" : result.substring(0, end);
    }
}
