/*
 * QuarkusMigration.java
 *
 * Copyright by toolarium, all rights reserved.
 *
 * This file is part of the toolarium common-gradle-build.
 *
 * The common-gradle-build is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * The common-gradle-build is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Foobar. If not, see <http://www.gnu.org/licenses/>.
 */
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;


/**
 * Migrates Quarkus services from the 3.40 LTS line to the 4.0 line.
 *
 * <p>The tool rewrites the mechanical changes (Quarkus version, renamed artifacts, renamed or removed
 * configuration properties, the Jackson 3 packages, moved classes) and reports every place which needs
 * a manual decision or a review because of a behaviour change. It follows the official Quarkus
 * migration guides after 3.40 up to 4.0 ({@code https://github.com/quarkusio/quarkus/wiki/Migration-Guides}).</p>
 *
 * <p>Single source file without dependencies, started with the Java source launcher (Java 17+):</p>
 * <pre>
 * java QuarkusMigration.java [--apply] [--allow-dirty] [--report &lt;file&gt;] [--target &lt;version&gt;] [&lt;dir&gt;...]
 * </pre>
 *
 * <p>A directory is either a service (contains a {@code gradle.properties} with {@code quarkusPluginVersion})
 * or a parent directory whose direct sub directories are services. Without {@code --apply} nothing is
 * written (dry run).</p>
 */
public final class QuarkusMigration {

    /** The Quarkus version the services are migrated to. */
    public static final String DEFAULT_TARGET_VERSION = "4.0.2.1";

    /** The Quarkus line the rules start from: an older service is migrated with a warning. */
    public static final String SOURCE_LINE = "3.40";

    /** The Quarkus line the services are migrated to: a service on this line or newer is skipped. */
    public static final String TARGET_LINE = "4.0";

    private static final String GRADLE_PROPERTIES = "gradle.properties";
    private static final String QUARKUS_PLUGIN_VERSION = "quarkusPluginVersion";
    private static final String PROJECT_GROUP_ID = "projectGroupId";
    private static final String MIGRATION_GUIDES = "https://github.com/quarkusio/quarkus/wiki/Migration-Guides";
    private static final String OPTION_APPLY = "--apply";
    private static final String OPTION_ALLOW_DIRTY = "--allow-dirty";
    private static final String OPTION_REPORT = "--report";
    private static final String OPTION_TARGET = "--target";
    private static final String OPTION_HELP = "--help";
    private static final String NEWLINE = "\n";
    private static final String SRC = "src";
    private static final String MAIN = "main";
    private static final String BUILD_GRADLE = "build.gradle";

    /** Optional profile prefix (also of a commented out entry) of a property line, group 1. */
    private static final String PROPERTY_PREFIX = "^(\\s*#?\\s*(?:%[\\w,-]+\\.)?)";

    /** Optional quoted name of a named datasource, persistence unit, client or cache, group 2. */
    private static final String NAMED = "((?:\"[^\"]+\"\\.)?)";

    /** The key ends in front of the separator. */
    private static final String KEY_END = "(?=\\s*[=:])";

    /** A Java version older than 21 in a gradle build. */
    private static final String JAVA_BEFORE_21 = "(?:1[._]8|8|1[1-9]|20)\\b";

    private static final Pattern VERSION_LINE = Pattern.compile("^(\\s*quarkusPluginVersion\\s*=\\s*)(\\S+)(.*)$");
    private static final Pattern LINE_VERSION = Pattern.compile("^(\\d+)\\.(\\d+)(?:\\.|$)");
    private static final Pattern JDBC_DRIVER = Pattern.compile("io\\.quarkus:quarkus-jdbc-(postgresql|oracle|mysql|mariadb|mssql|db2)");
    private static final Pattern DB_VERSION = Pattern.compile("^\\s*(?:%prod\\.)?quarkus\\.datasource\\.(?:\"[^\"]+\"\\.)?db-version\\s*[=:]", Pattern.MULTILINE);
    private static final Pattern JACKSON_EXTENSION = Pattern.compile("io\\.quarkus:quarkus-(?:rest|resteasy|rest-client|resteasy-client)-jackson\\b|io\\.quarkus:quarkus-jackson\\b");
    private static final Pattern REST_EXTENSION = Pattern.compile("io\\.quarkus:quarkus-(?:rest|resteasy)(?:-jackson|-jsonb)?[\"':]");
    private static final Pattern JSON_LOGGING = Pattern.compile("quarkus-logging-json");
    private static final Pattern LOG_FORMAT = Pattern.compile("^\\s*(?:%[\\w,-]+\\.)?quarkus\\.log\\.(?:console|file|syslog|socket|handler\\.[^=:\\s]+)\\.format\\s*[=:]", Pattern.MULTILINE);
    private static final Pattern GUARD_ANNOTATION = Pattern.compile("^\\s*@(?:[\\w.]+\\.)?(?:Retry|CircuitBreaker|Timeout|Fallback|Bulkhead|RateLimit|ApplyGuard|ApplyFaultTolerance"
            + "|RetryWhen|BeforeRetry|ExponentialBackoff|FibonacciBackoff|CustomBackoff)\\b");
    private static final Pattern BLOCKING_ANNOTATION = Pattern.compile("^\\s*@(?:[\\w.]+\\.)?(?:Blocking|NonBlocking)\\b");
    private static final Pattern ANNOTATION_OR_BLANK = Pattern.compile("^\\s*(@.*|//.*|)$");
    private static final Pattern CONFIGURATION_PROPERTIES = Pattern.compile("^\\s*@(?:[\\w.]+\\.)?ConfigurationProperties\\b");
    private static final Pattern INTERFACE = Pattern.compile("\\binterface\\s+\\w+");
    private static final int MAX_ANNOTATION_LINES = 10;

    private static final List<Rewrite> REWRITES = List.of(
            // gradle build files
            new Rewrite(Scope.GRADLE, "io\\.quarkus:quarkus-junit5(?=[-\"':])", "io.quarkus:quarkus-junit",
                    "`quarkus-junit5*` artifacts renamed to `quarkus-junit*`, the relocations are dropped (4.0)"),
            new Rewrite(Scope.GRADLE, "io\\.quarkus\\.junit5:junit5-virtual-threads", "io.quarkus.junit:junit-virtual-threads",
                    "Virtual threads test artifact renamed, the relocation is dropped (4.0)"),
            new Rewrite(Scope.GRADLE, "io\\.quarkus:quarkus-hibernate-panache-next(?=[-\"':])", "io.quarkus:quarkus-data-hibernate",
                    "Panache Next is Quarkus Data, the relocation is dropped (4.0)"),
            new Rewrite(Scope.GRADLE, "io\\.quarkus:quarkus-hibernate-search-orm-coordination-outbox-polling(?=[-\"':])", "io.quarkus:quarkus-hibernate-search-orm-outbox-polling",
                    "Hibernate Search outbox polling artifact renamed, the relocation is dropped (4.0)"),
            new Rewrite(Scope.GRADLE, "io\\.quarkus:quarkus-webjars-locator(?=[-\"':])", "io.quarkus:quarkus-web-dependency-locator",
                    "`quarkus-webjars-locator` renamed, the relocation is dropped (4.0)"),
            new Rewrite(Scope.GRADLE, "io\\.quarkus:quarkus-test-spring(?=[\"':])", "io.quarkus:quarkus-spring-test",
                    "`quarkus-test-spring` renamed to `quarkus-spring-test` (4.0)"),
            new Rewrite(Scope.GRADLE, "io\\.netty\\.incubator:netty-incubator-transport-native-io_uring(?=[\"':])", "io.netty:netty-transport-native-io_uring",
                    "io_uring transport moved into Netty 4.2 (4.0): remove an explicit version, the Quarkus BOM manages it"),
            new Rewrite(Scope.GRADLE, "org\\.flywaydb:flyway-database-mongodb(?=[\"':])", "org.flywaydb:flyway-database-nc-mongodb",
                    "Flyway MongoDB support renamed (4.0)"),
            new Rewrite(Scope.GRADLE, "com\\.fasterxml\\.jackson\\.core:jackson-(databind|core)(?=[\"':])", "tools.jackson.core:jackson-$1",
                    "Jackson 3: group id `tools.jackson.core` (4.0), `jackson-annotations` keeps `com.fasterxml.jackson.core`"),
            new Rewrite(Scope.GRADLE, "com\\.fasterxml\\.jackson\\.(dataformat|datatype|module|jakarta\\.rs|jr):(?!jackson-(?:datatype-jsr310|datatype-jdk8|module-parameter-names)\\b)",
                    "tools.jackson.$1:", "Jackson 3: group id `tools.jackson.*` (4.0)"),

            // configuration properties
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.hibernate-orm\\." + NAMED + "database\\.generation\\.create-schemas" + KEY_END,
                    "$1quarkus.hibernate-orm.$2schema-management.create-schemas", "Hibernate ORM schema management property removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.hibernate-orm\\." + NAMED + "database\\.generation\\.halt-on-error" + KEY_END,
                    "$1quarkus.hibernate-orm.$2schema-management.halt-on-error", "Hibernate ORM schema management property removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.hibernate-orm\\." + NAMED + "database\\.generation" + KEY_END,
                    "$1quarkus.hibernate-orm.$2schema-management.strategy", "Hibernate ORM schema management property removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.hibernate-orm\\." + NAMED + "batch-fetch-size" + KEY_END,
                    "$1quarkus.hibernate-orm.$2fetch.batch-size", "Hibernate ORM property removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.hibernate-orm\\." + NAMED + "max-fetch-depth" + KEY_END,
                    "$1quarkus.hibernate-orm.$2fetch.max-depth", "Hibernate ORM property removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.hibernate-orm\\." + NAMED + "multitenant-schema-datasource" + KEY_END,
                    "$1quarkus.hibernate-orm.$2datasource", "Hibernate ORM property removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.hibernate-orm\\." + NAMED + "log\\.bind-param" + KEY_END,
                    "$1quarkus.hibernate-orm.$2log.bind-parameters", "Hibernate ORM property removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.hibernate-search-orm\\." + NAMED + "automatic-indexing\\.synchronization\\.strategy" + KEY_END,
                    "$1quarkus.hibernate-search-orm.$2indexing.plan.synchronization.strategy", "Hibernate Search property removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "(quarkus\\.(?:log\\.(?:console|file|syslog|socket|handler\\.[\\w-]+\\.(?:\"[^\"]+\"|[\\w-]+))(?:\\.async)?"
                    + "|keycloak\\.policy-enforcer|snapstart|smallrye-health\\.ui|smallrye-graphql\\.ui|smallrye-openapi|swagger-ui))\\.enable" + KEY_END,
                    "$1$2.enabled", "`.enable` properties removed, replaced by `.enabled` (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "(quarkus\\.log\\.(?:console|file|syslog|socket|handler\\.[\\w-]+\\.(?:\"[^\"]+\"|[\\w-]+))\\.async)" + KEY_END,
                    "$1$2.enabled", "`.async` logging properties removed, replaced by `.async.enabled` (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.log\\.console\\.json" + KEY_END,
                    "$1quarkus.log.console.json.enabled", "`quarkus.log.console.json` removed, replaced by `quarkus.log.console.json.enabled` (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.debug\\.dump-build-metrics" + KEY_END,
                    "$1quarkus.builder.metrics.enabled", "Build metrics property removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.package\\.(?:create-appcds|jar\\.appcds\\.enabled|jar\\.appcds\\.use-aot)" + KEY_END,
                    "$1quarkus.package.jar.aot.enabled", "AppCDS replaced by the AOT cache (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.package\\.compress-jar" + KEY_END,
                    "$1quarkus.package.jar.compress", "`quarkus.package.*` compatibility layer removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.package\\.(filter-optional-dependencies|add-runner-suffix|user-configured-ignored-entries|user-providers-directory"
                    + "|included-optional-dependencies|include-dependency-list|decompiler\\.enabled|decompiler\\.jar-directory|manifest\\.add-implementation-entries)" + KEY_END,
                    "$1quarkus.package.jar.$2", "`quarkus.package.*` compatibility layer removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.package\\.manifest\\.(attributes|sections)\\.",
                    "$1quarkus.package.jar.manifest.$2.", "`quarkus.package.*` compatibility layer removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.oidc\\.((?:\"[^\"]+\"\\.|[\\w-]+\\.)?)authentication\\.pkce-secret" + KEY_END,
                    "$1quarkus.oidc.$2authentication.state-secret", "OIDC `pkce-secret` removed, replaced by `state-secret` (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.keycloak\\.policy-enforcer\\.((?:tenant\\.(?:\"[^\"]+\"|[\\w-]+)\\.)?paths\\.(?:\"[^\"]+\"|[\\w-]+))\\.path" + KEY_END,
                    "$1quarkus.keycloak.policy-enforcer.$2.paths", "Keycloak policy enforcer `path` removed, replaced by `paths` (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.rest-client\\.multipart\\.max-chunk-size" + KEY_END,
                    "$1quarkus.rest-client.max-chunk-size", "REST client property removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.infinispan-client\\." + NAMED + "server-list" + KEY_END,
                    "$1quarkus.infinispan-client.$2hosts", "Infinispan client property removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.infinispan-client\\." + NAMED + "auth-(username|password)" + KEY_END,
                    "$1quarkus.infinispan-client.$2$3", "Infinispan client property removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.mailer\\." + NAMED + "ssl" + KEY_END,
                    "$1quarkus.mailer.$2tls", "`quarkus.mailer.ssl` removed, replaced by `quarkus.mailer.tls` (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.micrometer\\.binder\\.vertx\\.(match-patterns|ignore-patterns)" + KEY_END,
                    "$1quarkus.micrometer.binder.http-server.$2", "Micrometer Vert.x binder properties removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.cache\\.redis\\." + NAMED + "ttl" + KEY_END,
                    "$1quarkus.cache.redis.$2expire-after-write", "Redis cache `ttl` removed, replaced by `expire-after-write` (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.redis\\." + NAMED + "hash-slot-cache-ttl" + KEY_END,
                    "$1quarkus.redis.$2topology-cache-ttl", "Redis property removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.(kubernetes|openshift|knative)\\.init-task-defaults\\.image" + KEY_END,
                    "$1quarkus.$2.init-task-defaults.wait-for-container.image", "Kubernetes init task property removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.(kubernetes|openshift|knative)\\.init-tasks\\.(\"[^\"]+\"|[\\w-]+)\\.image" + KEY_END,
                    "$1quarkus.$2.init-tasks.$3.wait-for-container.image", "Kubernetes init task property removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.(http|management)\\.ssl\\.certificate\\.key-store-key-alias" + KEY_END,
                    "$1quarkus.$2.ssl.certificate.key-store-alias", "HTTP key store property removed (4.0)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.(http|management)\\.ssl\\.certificate\\.key-store-key-password(-key)?" + KEY_END,
                    "$1quarkus.$2.ssl.certificate.key-store-alias-password$3", "HTTP key store property removed (4.0)"),

            // java sources
            new Rewrite(Scope.JAVA, "\\bcom\\.fasterxml\\.jackson\\.core\\.JsonProcessingException\\b", "tools.jackson.core.JacksonException",
                    "Jackson 3: `JsonProcessingException` is `JacksonException`, unchecked (4.0)"),
            new Rewrite(Scope.JAVA, "\\bcom\\.fasterxml\\.jackson\\.databind\\.JsonMappingException\\b", "tools.jackson.databind.DatabindException",
                    "Jackson 3: `JsonMappingException` is `DatabindException`, unchecked (4.0)"),
            new Rewrite(Scope.JAVA, "\\bJsonProcessingException\\b", "JacksonException",
                    "Jackson 3: `JsonProcessingException` is `JacksonException`, unchecked (4.0)"),
            new Rewrite(Scope.JAVA, "\\bJsonMappingException\\b", "DatabindException",
                    "Jackson 3: `JsonMappingException` is `DatabindException`, unchecked (4.0)"),
            new Rewrite(Scope.JAVA, "\\bcom\\.fasterxml\\.jackson\\.(databind|core)\\b", "tools.jackson.$1",
                    "Jackson 3: packages renamed (4.0), `com.fasterxml.jackson.annotation` stays"),
            new Rewrite(Scope.JAVA, "\\bcom\\.fasterxml\\.jackson\\.(datatype|dataformat|module)\\.(?!(?:jsr310|jdk8|paramnames)\\b)", "tools.jackson.$1.",
                    "Jackson 3: packages renamed (4.0)"),
            new Rewrite(Scope.JAVA, "\\bio\\.micrometer\\.prometheus\\.(PrometheusMeterRegistry|PrometheusConfig|PrometheusNamingConvention|PrometheusRenameFilter)\\b",
                    "io.micrometer.prometheusmetrics.$1", "Prometheus client 1.x: Micrometer registry package renamed (4.0)"),
            new Rewrite(Scope.JAVA, "\\bio\\.quarkus\\.data\\.hibernate\\.stateless\\b", "io.quarkus.data.hibernate.record",
                    "Quarkus Data: package `stateless` renamed to `record` (4.0)"),
            new Rewrite(Scope.JAVA, "\\.managedBlocking\\(\\)", ".managed()", "Quarkus Data: accessor renamed (4.0)"),
            new Rewrite(Scope.JAVA, "\\.statelessBlocking\\(\\)", ".record()", "Quarkus Data: accessor renamed (4.0)"),
            new Rewrite(Scope.JAVA, "\\.statelessReactive\\(\\)", ".recordReactive()", "Quarkus Data: accessor renamed (4.0)"),
            new Rewrite(Scope.JAVA, "\\bio\\.quarkus\\.oidc\\.client\\.filter\\.OidcClientRequestFilter\\b", "io.quarkus.oidc.client.resteasy.filter.OidcClientRequestFilter",
                    "RESTEasy OIDC client filter moved (4.0)"),
            new Rewrite(Scope.JAVA, "\\.automaticIndexingSynchronizationStrategy\\(", ".indexingPlanSynchronizationStrategy(",
                    "Hibernate Search 9: method renamed (4.0)"));

    private static final List<Check> CHECKS = List.of(
            // java version
            new Check(Scope.GRADLE_PROPERTIES, Severity.ACTION, "^\\s*(?:source|target)Compatibility\\s*=\\s*['\"]?(?:JavaVersion\\.VERSION_)?" + JAVA_BEFORE_21,
                    "Quarkus 4 requires Java 21 or newer, 25 is recommended (4.0)"),
            new Check(Scope.GRADLE, Severity.ACTION, "^\\s*(?:java\\.)?(?:source|target)Compatibility\\s*=\\s*['\"]?(?:JavaVersion\\.VERSION_)?" + JAVA_BEFORE_21
                    + "|JavaLanguageVersion\\.of\\(\\s*" + JAVA_BEFORE_21 + "|\\brelease\\s*(?:=|\\.set\\()\\s*" + JAVA_BEFORE_21,
                    "Quarkus 4 requires Java 21 or newer, 25 is recommended (4.0)"),

            // gradle build files
            new Check(Scope.GRADLE, Severity.CHECK, "io\\.quarkus:quarkus-keycloak-authorization\\b",
                    "Path-based HTTP security (4.0): since 3.40.2.1 / 4.0.2.1 (CVE-2026-121844, CVE-2026-121840) a request with an ambiguous path (`.` or `..` after decoding, a backslash, `%2F` with matrix parameters) is answered with 400 before authentication: move such values (e.g. Windows paths) from path parameters to query parameters or the body"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "quarkus\\.http\\.auth\\.permission\\.[^.=:\\s]+\\.paths" + KEY_END,
                    "Path-based HTTP security (4.0): since 3.40.2.1 / 4.0.2.1 (CVE-2026-121844, CVE-2026-121840) a request with an ambiguous path (`.` or `..` after decoding, a backslash, `%2F` with matrix parameters) is answered with 400 before authentication: move such values (e.g. Windows paths) from path parameters to query parameters or the body"),
            new Check(Scope.GRADLE, Severity.ACTION, "com\\.fasterxml\\.jackson\\.(?:datatype:jackson-datatype-(?:jsr310|jdk8)|module:jackson-module-parameter-names)\\b",
                    "Merged into `jackson-databind` 3 (4.0): remove the dependency and the module registration"),
            new Check(Scope.GRADLE, Severity.ACTION, "tools\\.jackson\\.[\\w.]+:[\\w-]+:2\\.",
                    "Jackson 3 artifact with a Jackson 2 version: remove the version, the Quarkus BOM manages it"),
            new Check(Scope.GRADLE, Severity.ACTION, "org\\.keycloak:keycloak-admin-client(?=[\"':])",
                    "Use the Jackson 3 variant `org.keycloak:keycloak-admin-client-jackson3` (4.0)"),
            new Check(Scope.GRADLE, Severity.ACTION, "io\\.quarkus:quarkus-scala\\b",
                    "The Scala 2 extension is no longer part of Quarkus (4.0)"),
            new Check(Scope.GRADLE, Severity.CHECK, "\\bforce\\s*\\(?\\s*[\"']",
                    "Forced version: compare it with the version the 4.0 BOM manages, a force can downgrade it. A platform-managed transitive belongs in the central dependency management"),
            new Check(Scope.GRADLE, Severity.CHECK, "quarkus-opentelemetry",
                    "OpenTelemetry defaults changed (4.0): OTLP protocol `http/protobuf` on port 4318, sampler `parentbased_traceidratio` with ratio 0.1, metrics and logs "
                    + "enabled; semantic conventions renamed (e.g. `deployment.environment` → `deployment.environment.name`): adapt configuration, dashboards and alerts"),
            new Check(Scope.GRADLE, Severity.CHECK, "quarkus-micrometer-registry-prometheus",
                    "Prometheus client 1.x (4.0): `jvm_info_total` → `jvm_total`, `http_server_requests_duration_seconds` → `http_server_requests_seconds`, "
                    + "counters are `Long`: adapt dashboards and alerts"),
            new Check(Scope.GRADLE, Severity.CHECK, "quarkus-grpc\\b",
                    "The separate gRPC server is removed (4.0): gRPC runs on the HTTP server, certificates must be file system paths"),
            new Check(Scope.GRADLE, Severity.CHECK, "quarkus-(?:avro|apicurio-registry-avro|confluent-registry-avro|messaging-pulsar)\\b",
                    "Avro deserialization rejects untrusted classes (4.0): configure `quarkus.avro.trusted-classes` / `trusted-packages`"),
            new Check(Scope.GRADLE, Severity.CHECK, "quarkus-spring-boot-properties",
                    "`@ConfigurationProperties` are bound by SmallRye Config mappings (4.0): kebab-case names, fields written directly, unknown properties fail"),
            new Check(Scope.GRADLE, Severity.CHECK, "quarkus-resteasy-client-oidc-filter",
                    "`io.quarkus.oidc.client.filter.OidcClientRequestFilter` removed from this extension (4.0): use `@OidcClientFilter`"),
            new Check(Scope.GRADLE, Severity.CHECK, "quarkus-flyway",
                    "Flyway 13 uses Jackson 3 (4.0)"),
            new Check(Scope.GRADLE, Severity.CHECK, "quarkus-elytron-security",
                    "With several realms the realm named `Quarkus` is the default (4.0): set `quarkus.security.elytron.default-realm-name`"),
            new Check(Scope.GRADLE, Severity.CHECK, "quarkus-hibernate-reactive",
                    "Hibernate Reactive 5.1 (4.0): `get()` throws `EntityNotFoundException`, failed operations mark the transaction rollback-only"),

            // configuration properties
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.package\\.type" + KEY_END,
                    "`quarkus.package.type` is no longer recognized (4.0): a jar type goes to `quarkus.package.jar.type`, native to `quarkus.native.enabled=true` "
                    + "(native-sources also `quarkus.native.sources-only=true`)"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.package\\.(?:appcds-builder-image|appcds-use-container|jar\\.appcds\\.builder-image|jar\\.appcds\\.use-container"
                    + "|decompiler\\.version)" + KEY_END,
                    "Removed without replacement (4.0): delete the property"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.native\\.enable-vm-inspection" + KEY_END,
                    "Removed (4.0): use `quarkus.native.monitoring` with the features, e.g. `heapdump,jfr`"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.native\\.resources\\.excludes" + KEY_END,
                    "Removed (4.0): use `reachability-metadata.json`"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.hibernate-orm\\.(?:\"[^\"]+\"\\.)?database\\.globally-quoted-identifiers" + KEY_END,
                    "Removed (4.0): use `quarkus.hibernate-orm.quote-identifiers.strategy` (`true` → `all`)"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.hibernate-orm\\.(?:\"[^\"]+\"\\.)?validation\\.enabled" + KEY_END,
                    "Removed (4.0): use `quarkus.hibernate-orm.validation.mode`"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.hibernate-orm\\.(?:\"[^\"]+\"\\.)?metadata-builder-contributor" + KEY_END,
                    "Removed (4.0): implement a `TypeContributor`, `FunctionContributor` or `AdditionalMappingContributor`"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.hibernate-orm\\.(?:\"[^\"]+\"\\.)?dialect\\.storage-engine" + KEY_END,
                    "Removed (4.0): use `quarkus.hibernate-orm.dialect.mysql.storage-engine` or `.mariadb.storage-engine`"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.hibernate-orm\\.(?:\"[^\"]+\"\\.)?log-session-metrics" + KEY_END,
                    "No effect any more (4.0): remove it, log the category `org.hibernate.session.metrics` at `DEBUG` instead"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.hibernate-search-orm\\.(?:\"[^\"]+\"\\.)?automatic-indexing\\.enable-dirty-check" + KEY_END,
                    "Removed without replacement (4.0): delete the property"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.oidc\\.(?:\"[^\"]+\"\\.|[\\w-]+\\.)?tls\\.(?!tls-configuration-name)",
                    "OIDC TLS properties removed (4.0): configure the TLS registry and reference it with `quarkus.oidc.tls.tls-configuration-name`"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.(?:oidc\\.(?:\"[^\"]+\"\\.|[\\w-]+\\.)?proxy\\.(?:host|port|username|password)"
                    + "|rest-client\\.(?:[^=:\\s]+\\.)?(?:proxy-address|proxy-user|proxy-password|non-proxy-hosts|proxy-connect-timeout)"
                    + "|redis\\.(?:\"[^\"]+\"\\.)?tcp\\.(?:proxy-options\\.|non-proxy-hosts)|smallrye-graphql-client\\.[^=:\\s]+\\.proxy-(?:host|port|username|password))"
                    + "|/mp-rest/proxyAddress",
                    "Proxy properties removed (4.0): define a `quarkus.proxy.\"<name>\".*` configuration and reference it with `proxy-configuration-name`"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.(?:mailer\\.(?:\"[^\"]+\"\\.)?(?:trust-all|key-store|key-store-password)|mongodb\\.(?:\"[^\"]+\"\\.)?tls-insecure)" + KEY_END,
                    "TLS properties removed (4.0): configure the TLS registry"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.(?:rest\\.qute\\.template-instance-non-blocking-type|mongodb\\.native\\.dns\\.use-vertx-dns-resolver"
                    + "|transaction-manager\\.unsafe-multiple-last-resources|smallrye-health\\.context-propagation|infinispan-client\\.(?:\"[^\"]+\"\\.)?near-cache-max-entries"
                    + "|infinispan-client\\.devservices\\.tracing\\.[\\w.-]+)" + KEY_END,
                    "Removed (4.0): delete the property, see the migration guide for its replacement"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.vertx\\.prefer-native-transport" + KEY_END,
                    "Removed (4.0): use `quarkus.vertx.native-transport` with `disabled`, `if-available` or `required`"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "quarkus\\.vertx\\.resolver\\.(?:cache-[\\w-]*time-to-live|host-refresh-period)" + KEY_END,
                    "Duration now (4.0): a bare number means seconds, `host-refresh-period` was milliseconds: add the unit, e.g. `500ms`"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "quarkus\\.http\\.compressors\\s*[=:].*\\bbr\\b",
                    "Brotli is opt-in (4.0): add `com.aayushatharva.brotli4j:brotli4j` and its `native-<os>-<arch>` artifact"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "[=:].*(?:\\$\\{.*\\\\,|\\\\,.*\\$\\{)",
                    "SmallRye Config 4 (4.0): backslashes in a value with `${...}` are expanded, a literal comma in a list needs four backslashes"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.vertx\\.worker-pool-size" + KEY_END,
                    "Removed (4.0): use `quarkus.vertx.event-loops-pool-size` or the Vert.x default"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.grpc\\.server\\.",
                    "The separate gRPC server is removed (4.0): gRPC uses `quarkus.http.port` and `quarkus.http.ssl.certificate.*`"),
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.spring-boot-properties\\.configuration-properties-naming-strategy" + KEY_END,
                    "Removed (4.0): use `@ConfigMapping(namingStrategy = ...)` on the class"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "quarkus\\.hibernate-orm\\.(?:\"[^\"]+\"\\.)?sql-load-script" + KEY_END,
                    "Deprecated (4.0), still works: `schema-management.init-script` / `data-management.init-script` with `data-management.strategy` replace it, "
                    + "it can not be combined with them"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "quarkus\\.datasource\\.(?:\"[^\"]+\"\\.)?db-version" + KEY_END,
                    "Hibernate ORM 8 minimum database versions (4.0): PostgreSQL 16 by default (dialect minimum 15), Oracle 23, MariaDB 11.4, MySQL 8.4, "
                    + "SQL Server 2022, Db2 12.1: the value must match the real database"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "quarkus\\.otel\\.traces\\.enabled\\s*[=:]\\s*false",
                    "No longer creates spans (4.0): for the old behaviour set `quarkus.otel.traces.exporter=none`"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "quarkus\\.otel\\.resource\\.attributes\\s*[=:].*\\bdeployment\\.environment=",
                    "Semantic convention renamed (4.0): `deployment.environment` → `deployment.environment.name`"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "quarkus\\.otel\\.exporter\\.otlp\\.(?:(?:traces|metrics|logs)\\.)?endpoint" + KEY_END,
                    "The OTLP default protocol is `http/protobuf` (4.0): protocol and port must match, set `quarkus.otel.exporter.otlp.protocol=grpc` for a gRPC endpoint"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "quarkus\\.vertx\\.use-async-dns" + KEY_END,
                    "Build time property now (4.0): a runtime value is ignored"),

            // java sources
            new Check(Scope.JAVA, Severity.ACTION, "\\b(?:JsonSerializer|JsonDeserializer|SerializerProvider)\\b",
                    "Jackson 3 (4.0): `JsonSerializer` → `ValueSerializer`, `JsonDeserializer` → `ValueDeserializer`, `SerializerProvider` → `SerializationContext`, "
                    + "the method signatures changed"),
            new Check(Scope.JAVA, Severity.ACTION, "\\b\\w*[mM]apper\\.(?:configure|registerModules?|findAndRegisterModules|setSerializationInclusion|setDefaultPropertyInclusion"
                    + "|setPropertyNamingStrategy|setDateFormat|setTimeZone|enable|disable)\\(",
                    "Jackson 3: `ObjectMapper` is immutable (4.0): configure it with `JsonMapper.builder()` or a `JsonMapperBuilderCustomizer`"),
            new Check(Scope.JAVA, Severity.ACTION, "\\bcom\\.fasterxml\\.jackson\\.(?:datatype\\.(?:jsr310|jdk8)|module\\.paramnames)\\b",
                    "Merged into `jackson-databind` 3 (4.0): remove the module and its registration"),
            new Check(Scope.JAVA, Severity.ACTION, "\\bObjectMapperCustomizer\\b",
                    "Removed (4.0): implement `io.quarkus.jackson.JsonMapperBuilderCustomizer#customize(JsonMapper.Builder)`"),
            new Check(Scope.JAVA, Severity.CHECK, "import\\s+tools\\.jackson\\.databind\\.(?:JsonNode|node\\.)",
                    "Jackson 3 renamed tree model methods, e.g. `fields()` → `properties()`, `asText()` → `asString()`, `TextNode` → `StringNode`: follow the compiler"),
            new Check(Scope.JAVA, Severity.ACTION, "\\.replicate\\(|\\bReplicationMode\\b",
                    "Removed in Hibernate ORM 8 (4.0)"),
            new Check(Scope.JAVA, Severity.ACTION, "\\borg\\.hibernate\\.jpa\\.QueryHints\\b",
                    "Removed in Hibernate ORM 8 (4.0): use `HibernateHints`, `SpecHints` or `AvailableHints`"),
            new Check(Scope.JAVA, Severity.ACTION, "\\borg\\.hibernate\\.transform\\.",
                    "Package removed in Hibernate ORM 8 (4.0): use a constructor or record result, or `org.hibernate.query.TupleTransformer`"),
            new Check(Scope.JAVA, Severity.ACTION, "@(?:org\\.hibernate\\.annotations\\.)?GenericGenerator\\b",
                    "Hibernate ORM 8 (4.0): `@GenericGenerator` with `name` or `strategy` must be replaced, e.g. by `@IdGeneratorType` or the JPA generators"),
            new Check(Scope.JAVA, Severity.ACTION, "\\bLockOptions\\b",
                    "Hibernate ORM 8 (4.0): `lock(Object, LockOptions)` / `refresh(Object, LockOptions)` removed, use `lock(Object, LockMode, LockOption...)` / "
                    + "`refresh(Object, RefreshOption...)`"),
            new Check(Scope.JAVA, Severity.ACTION, "\\bSearch\\.(?:toJpaQuery|toOrmQuery)\\(|\\bAutomaticIndexingSynchronizationStrategy\\b",
                    "Removed in Hibernate Search 9 (4.0): use the search session API, `IndexingPlanSynchronizationStrategy`"),
            new Check(Scope.JAVA, Severity.ACTION, "\\bnew\\s+OidcTenantConfig\\s*\\(|\\bOidcTenantConfig\\b.*\\.set[A-Z]\\w*\\(",
                    "`OidcTenantConfig` constructors and setters removed (4.0): use `OidcTenantConfig.builder()`"),
            new Check(Scope.JAVA, Severity.ACTION, "\\bio\\.quarkus\\.oidc\\.client\\.OidcClientConfig\\b",
                    "Removed (4.0): use `io.quarkus.oidc.client.runtime.OidcClientConfig.builder()`"),
            new Check(Scope.JAVA, Severity.ACTION, "\\bio\\.prometheus\\.client\\.",
                    "Prometheus simpleclient removed (4.0): use the Prometheus client 1.x API, e.g. `io.prometheus.metrics.tracer.common.SpanContext`"),
            new Check(Scope.JAVA, Severity.CHECK, "@(?:io\\.quarkus\\.arc\\.)?DefaultBean\\b",
                    "Deprecated for removal (4.0): `@jakarta.enterprise.inject.Reserve` with `@Priority(0)` replaces it"),
            new Check(Scope.JAVA, Severity.CHECK, "\\bStatelessSession\\b.*\\.insert\\(",
                    "`StatelessSession.insert()` no longer returns the identifier (4.0)"),
            new Check(Scope.JAVA, Severity.CHECK, "(?i)@Named(?:Native)?Query\\s*\\(.*\"\\s*(?:update|delete|insert)\\b",
                    "Named mutations use `@NamedStatement` / `@NamedNativeStatement` in Hibernate ORM 8 (4.0)"),
            new Check(Scope.JAVA, Severity.CHECK, "\\bSseEventSink\\b",
                    "`SseEventSink.close()` throws `IOException` now (4.0)"),
            new Check(Scope.JAVA, Severity.CHECK, "\\bH2DatabaseTestResource\\b",
                    "Deprecated (4.0): use the H2 Dev Services"),
            new Check(Scope.JAVA, Severity.ACTION, "\\bRedisHostsProvider\\b",
                    "`RedisHostsProvider.getHosts()` returns `Collection<URI>` now (4.0), binary incompatible"),
            new Check(Scope.JAVA, Severity.ACTION, "\\bKubernetesClientObjectMapperCustomizer\\b",
                    "Kubernetes Client 8 is Jackson 3 based (4.0): implement `KubernetesClientJsonMapperBuilderCustomizer` instead"),
            new Check(Scope.JAVA, Severity.CHECK, "import\\s+org\\.yaml\\.snakeyaml\\.",
                    "SnakeYAML is no longer a transitive dependency of the Kubernetes Client (4.0): declare `org.yaml:snakeyaml` if it is used"),
            new Check(Scope.JAVA, Severity.CHECK, "\\bBasicWebSocketConnector\\b",
                    "`BasicWebSocketConnector` no longer appends a trailing slash to the base URI path (4.0)"),
            new Check(Scope.JAVA, Severity.CHECK, "import\\s+org\\.springframework\\.boot\\.context\\.properties\\.ConfigurationProperties\\s*;",
                    "`@ConfigurationProperties` are bound by SmallRye Config mappings (4.0): kebab-case names, fields written directly, unknown properties fail"));


    private final boolean apply;
    private final boolean allowDirty;
    private final String targetVersion;


    /**
     * Constructor for QuarkusMigration.
     *
     * @param apply true to write the changes, false for a dry run
     * @param allowDirty true to migrate a service with uncommitted changes as well
     * @param targetVersion the Quarkus version to migrate to
     */
    public QuarkusMigration(boolean apply, boolean allowDirty, String targetVersion) {
        this.apply = apply;
        this.allowDirty = allowDirty;
        this.targetVersion = targetVersion;
    }


    /**
     * Main entry point.
     *
     * @param args the command line arguments, see {@link #usage()}
     */
    public static void main(String[] args) {
        boolean apply = false;
        boolean allowDirty = false;
        String targetVersion = DEFAULT_TARGET_VERSION;
        Path reportFile = null;
        List<Path> directories = new ArrayList<>();

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (OPTION_APPLY.equals(arg)) {
                apply = true;
            } else if (OPTION_ALLOW_DIRTY.equals(arg)) {
                allowDirty = true;
            } else if (OPTION_REPORT.equals(arg) && i + 1 < args.length) {
                i++;
                reportFile = Paths.get(args[i]);
            } else if (OPTION_TARGET.equals(arg) && i + 1 < args.length) {
                i++;
                targetVersion = args[i];
            } else if (OPTION_HELP.equals(arg) || arg.startsWith("-")) {
                System.out.println(usage());
                System.exit(2);
            } else {
                directories.add(Paths.get(arg));
            }
        }

        if (directories.isEmpty()) {
            directories.add(Paths.get("."));
        }

        try {
            QuarkusMigration migration = new QuarkusMigration(apply, allowDirty, targetVersion);
            String report = migration.run(directories);
            System.out.println(report);
            if (reportFile != null) {
                Files.writeString(reportFile, report, StandardCharsets.UTF_8);
                System.out.println("Report written to " + reportFile.toAbsolutePath());
            }
        } catch (IOException e) {
            System.err.println("Migration failed: " + e.getMessage());
            System.exit(1);
        }
    }


    /**
     * Returns the usage text.
     *
     * @return the usage text
     */
    public static String usage() {
        return "Usage: java QuarkusMigration.java [--apply] [--allow-dirty] [--report <file>] [--target <version>] [<dir>...]" + NEWLINE
                + NEWLINE
                + "Migrates Quarkus services older than " + TARGET_LINE + " to " + DEFAULT_TARGET_VERSION + " (rules from " + SOURCE_LINE + " on)." + NEWLINE
                + "  <dir>          a service or a directory whose sub directories are services (default: .)" + NEWLINE
                + "  --apply        write the changes (default: dry run, nothing is written)" + NEWLINE
                + "  --allow-dirty  also migrate services with uncommitted git changes" + NEWLINE
                + "  --report       additionally write the markdown report to <file>" + NEWLINE
                + "  --target       the target Quarkus version (default: " + DEFAULT_TARGET_VERSION + ")" + NEWLINE
                + NEWLINE
                + "A dependency of the " + PROJECT_GROUP_ID + " of the service (gradle.properties) or one of its sub groups is reported:" + NEWLINE
                + "it is a library of the organization which must be released for Quarkus 4 first." + NEWLINE;
    }


    /**
     * Returns the checks of a service: the rules and the check for the libraries of its own group.
     *
     * @param projectGroupId the {@code projectGroupId} of the service; it includes its sub groups. May be {@code null}
     * @return the checks
     */
    static List<Check> checksOf(String projectGroupId) {
        if (projectGroupId == null || projectGroupId.isBlank()) {
            return CHECKS;
        }
        String group = projectGroupId.trim();
        Check library = new Check(Scope.GRADLE, Severity.CHECK, "(?<![\\w.-])" + Pattern.quote(group) + "(?:\\.[\\w-]+)*:[\\w.-]+(?=[\"':@])",
                "Organization library (" + PROJECT_GROUP_ID + " `" + group + "`): it must be released for Quarkus 4 (Jackson 3, Hibernate ORM 8, Java 21) "
                + "before this service can move");
        return Stream.concat(CHECKS.stream(), Stream.of(library)).collect(Collectors.toList());
    }


    /**
     * Migrates all services found in the given directories.
     *
     * @param directories services or parent directories of services
     * @return the markdown report
     * @throws IOException in case a file could not be read or written
     */
    public String run(List<Path> directories) throws IOException {
        List<Path> services = new ArrayList<>();
        for (Path directory : directories) {
            services.addAll(discover(directory));
        }

        List<ServiceResult> results = new ArrayList<>();
        for (Path service : services) {
            results.add(migrate(service));
        }

        return report(results);
    }


    /**
     * Finds the services of a directory: the directory itself or its direct sub directories.
     *
     * @param directory the directory
     * @return the service directories, sorted by name
     * @throws IOException in case the directory could not be read
     */
    List<Path> discover(Path directory) throws IOException {
        if (readVersion(directory) != null) {
            return List.of(directory);
        }

        if (!Files.isDirectory(directory)) {
            throw new IOException("Not a directory: " + directory);
        }

        try (Stream<Path> children = Files.list(directory)) {
            List<Path> services = new ArrayList<>();
            for (Path child : children.sorted().collect(Collectors.toList())) {
                if (Files.isDirectory(child) && readVersion(child) != null) {
                    services.add(child);
                }
            }
            return services;
        }
    }


    /**
     * Migrates a single service.
     *
     * @param service the service directory
     * @return the result
     * @throws IOException in case a file could not be read or written
     */
    ServiceResult migrate(Path service) throws IOException {
        String version = readVersion(service);
        ServiceResult result = new ServiceResult(service, version);

        int[] line = parseLine(version);
        if (line == null) {
            result.skip("Quarkus version " + version + " can not be read");
            return result;
        }

        if (compareLines(line, parseLine(TARGET_LINE)) >= 0) {
            result.skip("already on Quarkus " + version + " (" + TARGET_LINE + " or newer), nothing to migrate");
            return result;
        }

        int source = compareLines(line, parseLine(SOURCE_LINE));
        if (source < 0) {
            result.warn("Quarkus " + version + " is older than " + SOURCE_LINE + ": the rules cover the changes from " + SOURCE_LINE
                    + " on, review the changes between " + version + " and " + SOURCE_LINE + " with the Quarkus migration guides");
        } else if (source > 0) {
            result.warn("Quarkus " + version + " is newer than " + SOURCE_LINE + ": parts migrated already are left as they are");
        }

        if (apply && !allowDirty && isDirty(service)) {
            result.skip("uncommitted changes, commit or stash them first (or use " + OPTION_ALLOW_DIRTY + ")");
            return result;
        }

        List<Check> checks = checksOf(readProperty(service, PROJECT_GROUP_ID));
        List<SourceFile> files = collectFiles(service);
        for (SourceFile file : files) {
            migrateFile(result, file, checks);
        }

        checkProject(result, files);

        if (apply) {
            for (SourceFile file : files) {
                file.write();
            }
        }
        return result;
    }


    /**
     * Rewrites and checks the lines of a file.
     *
     * @param result the service result
     * @param file the file
     * @param checks the checks of the service
     */
    private void migrateFile(ServiceResult result, SourceFile file, List<Check> checks) {
        Path relative = result.getService().relativize(file.getPath());
        for (int i = 0; i < file.getLines().size(); i++) {
            String line = file.getLines().get(i);
            String migrated = line;

            if (file.getScopes().contains(Scope.GRADLE_PROPERTIES)) {
                migrated = migrateVersion(result, relative, i + 1, migrated);
            }

            for (Rewrite rewrite : REWRITES) {
                if (rewrite.appliesTo(file.getScopes())) {
                    String rewritten = rewrite.getPattern().matcher(migrated).replaceAll(rewrite.getReplacement());
                    if (!rewritten.equals(migrated)) {
                        result.addChange(new Change(relative, i + 1, migrated, rewritten, rewrite.getDescription()));
                        migrated = rewritten;
                    }
                }
            }

            if (!migrated.equals(line)) {
                file.getLines().set(i, migrated);
            }

            for (Check check : checks) {
                if (check.appliesTo(file.getScopes()) && check.getPattern().matcher(migrated).find()) {
                    result.addFinding(check.getSeverity(), check.getMessage(), relative, i + 1, migrated);
                }
            }
        }

        if (file.getScopes().contains(Scope.JAVA)) {
            checkGuardedMethods(result, relative, file.getLines());
            checkConfigurationInterfaces(result, relative, file.getLines());
        }
    }


    /**
     * Reports {@code @Blocking} / {@code @NonBlocking} on a method guarded by fault tolerance annotations, which fails the build
     * with SmallRye Fault Tolerance 7.
     *
     * @param result the service result
     * @param relative the relative file path
     * @param lines the lines of the file
     */
    private void checkGuardedMethods(ServiceResult result, Path relative, List<String> lines) {
        for (int i = 0; i < lines.size(); i++) {
            if (!BLOCKING_ANNOTATION.matcher(lines.get(i)).find()) {
                continue;
            }

            int start = i;
            while (start > 0 && ANNOTATION_OR_BLANK.matcher(lines.get(start - 1)).matches()) {
                start--;
            }
            int end = i;
            while (end + 1 < lines.size() && ANNOTATION_OR_BLANK.matcher(lines.get(end + 1)).matches()) {
                end++;
            }

            for (int j = start; j <= end; j++) {
                if (GUARD_ANNOTATION.matcher(lines.get(j)).find()) {
                    result.addFinding(Severity.ACTION, "SmallRye Fault Tolerance 7 (4.0): `@Blocking` / `@NonBlocking` on a guarded method fail the build, "
                            + "use `@Asynchronous` instead of `@Blocking` and remove `@NonBlocking`", relative, i + 1, lines.get(i));
                    break;
                }
            }
        }
    }


    /**
     * Reports {@code @ConfigurationProperties} on an interface, which fails the build since 4.0.
     *
     * @param result the service result
     * @param relative the relative file path
     * @param lines the lines of the file
     */
    private void checkConfigurationInterfaces(ServiceResult result, Path relative, List<String> lines) {
        for (int i = 0; i < lines.size(); i++) {
            if (!CONFIGURATION_PROPERTIES.matcher(lines.get(i)).find()) {
                continue;
            }

            for (int j = i + 1; j < lines.size() && j <= i + MAX_ANNOTATION_LINES; j++) {
                if (INTERFACE.matcher(lines.get(j)).find()) {
                    result.addFinding(Severity.ACTION, "`@ConfigurationProperties` on an interface fails the build (4.0): use a class or `@ConfigMapping`",
                            relative, i + 1, lines.get(i));
                    break;
                }
                if (!ANNOTATION_OR_BLANK.matcher(lines.get(j)).matches()) {
                    break;
                }
            }
        }
    }


    /**
     * Raises the Quarkus version of a gradle.properties line.
     *
     * @param result the service result
     * @param relative the relative file path
     * @param lineNumber the line number
     * @param line the line
     * @return the migrated line
     */
    private String migrateVersion(ServiceResult result, Path relative, int lineNumber, String line) {
        Matcher matcher = VERSION_LINE.matcher(line);
        if (!matcher.matches() || matcher.group(2).equals(targetVersion)) {
            return line;
        }

        String migrated = matcher.group(1) + targetVersion + matcher.group(3);
        result.addChange(new Change(relative, lineNumber, line, migrated, "Quarkus version raised to " + targetVersion));
        return migrated;
    }


    /**
     * Checks which need more than a single line.
     *
     * @param result the service result
     * @param files the files of the service
     * @throws IOException in case a file could not be read
     */
    private void checkProject(ServiceResult result, List<SourceFile> files) throws IOException {
        String gradle = joinScope(files, Scope.GRADLE);
        String mainProperties = joinMainProperties(result.getService(), files);
        Path buildGradle = Paths.get(BUILD_GRADLE);

        Matcher driver = JDBC_DRIVER.matcher(gradle);
        while (driver.find()) {
            result.addDriver(driver.group(1));
        }

        if (!result.getDrivers().isEmpty() && !DB_VERSION.matcher(mainProperties).find()) {
            result.addFinding(Severity.ACTION, "Hibernate ORM 8 raises the minimum database versions (4.0): PostgreSQL 16 (dialect minimum 15), Oracle 23, MariaDB 11.4, "
                    + "MySQL 8.4, SQL Server 2022, Db2 12.1. The startup fails on an older database: upgrade it or set `quarkus.datasource.db-version` to the real version",
                    Paths.get("src/main/resources/application.properties"), 0, "");
        }

        if (JACKSON_EXTENSION.matcher(gradle).find()) {
            result.addFinding(Severity.CHECK, "Jackson 3 defaults (4.0): trailing tokens and `null` for primitives fail, `@JsonView` excludes properties without a view, "
                    + "getters are no longer used as setters. The old behaviour: `quarkus.jackson.fail-on-trailing-tokens=false`, `fail-on-null-for-primitives=false`, "
                    + "`default-view-inclusion=true`, `use-getters-as-setters=true`", buildGradle, 0, "");
        }

        if (REST_EXTENSION.matcher(gradle).find()) {
            result.addFinding(Severity.CHECK, "`;` is no longer a query parameter delimiter (4.0): `quarkus.http.use-semicolon-as-query-param-delimiter=true` restores it",
                    buildGradle, 0, "");
        }

        if (JSON_LOGGING.matcher(gradle).find() && LOG_FORMAT.matcher(mainProperties).find()) {
            result.addFinding(Severity.CHECK, "A log handler with a custom `format` uses it also with JSON logging enabled (4.0): remove the format or set `json.enabled=true` "
                    + "on the handler", Paths.get("src/main/resources/application.properties"), 0, "");
        }

        Path service = result.getService();
        Path resources = service.resolve("src/main/resources");
        if (Files.exists(resources.resolve("import.sql")) && (Files.exists(resources.resolve("schema.sql")) || Files.exists(resources.resolve("data.sql")))) {
            result.addFinding(Severity.ACTION, "`import.sql` together with `schema.sql` or `data.sql` fails the build (4.0)", Paths.get("src/main/resources/import.sql"), 0, "");
        }

        for (String name : List.of("src/main/resources/application.yaml", "src/main/resources/application.yml")) {
            if (Files.exists(service.resolve(name))) {
                result.addFinding(Severity.ACTION, "YAML configuration is not migrated by this tool: apply the property renames of the Quarkus migration guides manually", Paths.get(name), 0, "");
            }
        }

        Path readme = service.resolve("README.md");
        if (Files.exists(readme)) {
            Pattern oldVersion = Pattern.compile("(?i)quarkus[^\\n]{0,40}" + Pattern.quote(result.getVersion()));
            List<String> lines = SourceFile.read(readme).getLines();
            for (int i = 0; i < lines.size(); i++) {
                if (oldVersion.matcher(lines.get(i)).find()) {
                    result.addFinding(Severity.CHECK, "Documentation names the old Quarkus version", Paths.get("README.md"), i + 1, lines.get(i));
                }
            }
        }
    }


    /**
     * Collects the files of a service the migration works on.
     *
     * @param service the service directory
     * @return the files
     * @throws IOException in case a file could not be read
     */
    private List<SourceFile> collectFiles(Path service) throws IOException {
        List<SourceFile> files = new ArrayList<>();
        files.add(SourceFile.read(service.resolve(GRADLE_PROPERTIES), Scope.GRADLE_PROPERTIES));

        try (Stream<Path> children = Files.list(service)) {
            for (Path path : children.sorted().collect(Collectors.toList())) {
                // Files.isRegularFile: the .gradle cache directory ends with .gradle as well
                if (Files.isRegularFile(path) && path.getFileName().toString().endsWith(".gradle")) {
                    files.add(SourceFile.read(path, Scope.GRADLE, Scope.GRADLE_AND_JAVA));
                }
            }
        }

        Path src = service.resolve(SRC);
        if (!Files.isDirectory(src)) {
            return files;
        }

        Path srcMain = src.resolve(MAIN);
        try (Stream<Path> walk = Files.walk(src)) {
            for (Path path : walk.filter(Files::isRegularFile).sorted(Comparator.naturalOrder()).collect(Collectors.toList())) {
                String name = path.getFileName().toString();
                if (name.endsWith(".java")) {
                    if (path.startsWith(srcMain)) {
                        files.add(SourceFile.read(path, Scope.JAVA, Scope.JAVA_MAIN, Scope.GRADLE_AND_JAVA));
                    } else {
                        files.add(SourceFile.read(path, Scope.JAVA, Scope.GRADLE_AND_JAVA));
                    }
                } else if (name.endsWith(".properties") && (name.startsWith("application") || "microprofile-config.properties".equals(name))) {
                    files.add(SourceFile.read(path, Scope.PROPERTIES));
                }
            }
        }
        return files;
    }


    /**
     * Joins the content of all files of a scope.
     *
     * @param files the files
     * @param scope the scope
     * @return the joined content
     */
    private static String joinScope(List<SourceFile> files, Scope scope) {
        return files.stream()
                .filter(file -> file.getScopes().contains(scope))
                .map(file -> String.join(NEWLINE, file.getLines()))
                .collect(Collectors.joining(NEWLINE));
    }


    /**
     * Joins the content of the main configuration properties.
     *
     * @param service the service directory
     * @param files the files
     * @return the joined content
     */
    private static String joinMainProperties(Path service, List<SourceFile> files) {
        Path srcMain = service.resolve(SRC).resolve(MAIN);
        return files.stream()
                .filter(file -> file.getScopes().contains(Scope.PROPERTIES) && file.getPath().startsWith(srcMain))
                .map(file -> String.join(NEWLINE, file.getLines()))
                .collect(Collectors.joining(NEWLINE));
    }


    /**
     * Reads the Quarkus version of a service.
     *
     * @param directory the directory
     * @return the version or null if the directory is no Quarkus service
     * @throws IOException in case the file could not be read
     */
    static String readVersion(Path directory) throws IOException {
        return readProperty(directory, QUARKUS_PLUGIN_VERSION);
    }


    /**
     * Reads a property of the {@code gradle.properties} of a service.
     *
     * @param directory the directory
     * @param name the property name
     * @return the value or null if the file or the property does not exist
     * @throws IOException in case the file could not be read
     */
    static String readProperty(Path directory, String name) throws IOException {
        Path properties = directory.resolve(GRADLE_PROPERTIES);
        if (!Files.isRegularFile(properties)) {
            return null;
        }

        Pattern property = Pattern.compile("^\\s*" + Pattern.quote(name) + "\\s*[=:]\\s*(\\S+)");
        for (String line : SourceFile.read(properties).getLines()) {
            Matcher matcher = property.matcher(line);
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        return null;
    }


    /**
     * Parses the line (major and minor version) of a Quarkus version.
     *
     * @param version the version, e.g. 3.40.1.2
     * @return major and minor version, or null if the version can not be parsed
     */
    static int[] parseLine(String version) {
        Matcher matcher = LINE_VERSION.matcher(version);
        if (!matcher.find()) {
            return null;
        }
        return new int[] {Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2))};
    }


    /**
     * Compares two Quarkus lines.
     *
     * @param line the first line (major, minor)
     * @param other the second line (major, minor)
     * @return a negative number, zero or a positive number if the first line is older, equal or newer
     */
    static int compareLines(int[] line, int[] other) {
        if (line[0] != other[0]) {
            return Integer.compare(line[0], other[0]);
        }
        return Integer.compare(line[1], other[1]);
    }


    /**
     * Checks whether a service has uncommitted git changes. A directory which is no git repository counts as clean.
     *
     * @param service the service directory
     * @return true if the working tree has uncommitted changes
     */
    private static boolean isDirty(Path service) {
        try {
            Process process = new ProcessBuilder("git", "-C", service.toString(), "status", "--porcelain")
                    .redirectErrorStream(false)
                    .start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            process.getErrorStream().readAllBytes();
            if (process.waitFor() != 0) {
                return false;
            }
            return !output.isBlank();
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }


    /**
     * Creates the markdown report.
     *
     * @param results the service results
     * @return the report
     */
    private String report(List<ServiceResult> results) {
        StringBuilder report = new StringBuilder();
        report.append("# Quarkus migration ").append(SOURCE_LINE).append(".x → ").append(targetVersion).append(NEWLINE).append(NEWLINE);
        if (apply) {
            report.append("Mode: **apply** — the changes below have been written.").append(NEWLINE);
        } else {
            report.append("Mode: **dry run** — nothing has been written, rerun with `").append(OPTION_APPLY).append("`.").append(NEWLINE);
        }
        report.append("Migration guides: ").append(MIGRATION_GUIDES).append(" (after ").append(SOURCE_LINE).append(" up to ").append(TARGET_LINE).append(")").append(NEWLINE).append(NEWLINE);

        if (results.isEmpty()) {
            report.append("No Quarkus service found.").append(NEWLINE);
            return report.toString();
        }

        report.append("| Service | Quarkus | Changes | Action | Check | Status |").append(NEWLINE);
        report.append("|---|---|---:|---:|---:|---|").append(NEWLINE);
        for (ServiceResult result : results) {
            report.append("| ").append(result.getName())
                  .append(" | ").append(result.getVersion())
                  .append(" | ").append(result.getChanges().size())
                  .append(" | ").append(result.count(Severity.ACTION))
                  .append(" | ").append(result.count(Severity.CHECK))
                  .append(" | ").append(result.getStatus())
                  .append(" |").append(NEWLINE);
        }

        for (ServiceResult result : results) {
            if (result.getSkipReason() == null) {
                appendService(report, result);
            }
        }
        return report.toString();
    }


    /**
     * Appends the details of a service to the report.
     *
     * @param report the report
     * @param result the service result
     */
    private void appendService(StringBuilder report, ServiceResult result) {
        report.append(NEWLINE).append("## ").append(result.getName()).append(NEWLINE);

        if (result.getWarning() != null) {
            report.append(NEWLINE).append("### Warning").append(NEWLINE).append(NEWLINE).append(result.getWarning()).append('.').append(NEWLINE);
        }

        report.append(NEWLINE).append("### Changes").append(NEWLINE).append(NEWLINE);
        if (result.getChanges().isEmpty()) {
            report.append("None.").append(NEWLINE);
        }
        for (Change change : result.getChanges()) {
            report.append("- `").append(reportPath(change.getFile())).append(':').append(change.getLine()).append("` ").append(change.getDescription()).append(NEWLINE)
                  .append("  - `").append(code(change.getBefore())).append('`').append(NEWLINE)
                  .append("  + `").append(code(change.getAfter())).append('`').append(NEWLINE);
        }

        appendFindings(report, "Action required", result.getFindings(Severity.ACTION));
        appendFindings(report, "To check", result.getFindings(Severity.CHECK));

        report.append(NEWLINE).append("### Next steps").append(NEWLINE).append(NEWLINE);
        report.append("1. Build and run with Java 21 or newer (25 recommended), also the Docker base image; Quarkus 4 needs Gradle 9.6 or newer.").append(NEWLINE);
        report.append("2. Use only organization libraries released for Quarkus 4 (Jackson 3, Hibernate ORM 8).").append(NEWLINE);
        report.append("3. Run `cb` and fix compile errors (Jackson 3, Hibernate ORM 8), startup failures and failing tests.").append(NEWLINE);
        if (!result.getDrivers().isEmpty()) {
            report.append("4. Verify startup, Liquibase and the test suite against the real database(s): ")
                  .append(String.join(", ", result.getDrivers())).append('.').append(NEWLINE);
        } else {
            report.append("4. Verify the service in a deployed environment.").append(NEWLINE);
        }
        report.append("5. Add a CHANGELOG entry, e.g. `- Quarkus upgraded to ").append(targetVersion).append(".`").append(NEWLINE);
    }


    /**
     * Appends findings grouped by message.
     *
     * @param report the report
     * @param title the section title
     * @param findings the findings grouped by message
     */
    private static void appendFindings(StringBuilder report, String title, Map<String, List<String>> findings) {
        if (findings.isEmpty()) {
            return;
        }

        report.append(NEWLINE).append("### ").append(title).append(NEWLINE).append(NEWLINE);
        for (Map.Entry<String, List<String>> entry : findings.entrySet()) {
            report.append("- ").append(entry.getKey()).append(NEWLINE);
            for (String location : entry.getValue()) {
                report.append("  - ").append(location).append(NEWLINE);
            }
        }
    }


    /**
     * Prepares a source line for an inline code span.
     *
     * @param line the line
     * @return the trimmed line without backticks
     */
    static String code(String line) {
        return line.strip().replace('`', '\'');
    }


    /**
     * Formats a relative file path for the report, always with '/' as separator independent of the platform.
     *
     * @param file the relative file path
     * @return the path with '/' as separator
     */
    static String reportPath(Path file) {
        return file.toString().replace(file.getFileSystem().getSeparator(), "/");
    }


    /**
     * The kind of file a rule applies to.
     */
    enum Scope {
        /** The gradle.properties of the service. */
        GRADLE_PROPERTIES,
        /** The gradle build files in the root of the service. */
        GRADLE,
        /** The gradle build files and the java sources. */
        GRADLE_AND_JAVA,
        /** The configuration properties. */
        PROPERTIES,
        /** All java sources. */
        JAVA,
        /** The java sources below src/main. */
        JAVA_MAIN
    }


    /**
     * The severity of a finding.
     */
    enum Severity {
        /** A change which has to be made by hand. */
        ACTION,
        /** A behaviour change which has to be reviewed. */
        CHECK
    }


    /**
     * A rule which rewrites a line.
     */
    static final class Rewrite {
        private final Scope scope;
        private final Pattern pattern;
        private final String replacement;
        private final String description;

        /**
         * Constructor for Rewrite.
         *
         * @param scope the scope
         * @param regex the regular expression
         * @param replacement the replacement
         * @param description the description for the report
         */
        Rewrite(Scope scope, String regex, String replacement, String description) {
            this.scope = scope;
            this.pattern = Pattern.compile(regex);
            this.replacement = replacement;
            this.description = description;
        }

        /**
         * Checks whether the rule applies to a file.
         *
         * @param scopes the scopes of the file
         * @return true if it applies
         */
        boolean appliesTo(List<Scope> scopes) {
            return scopes.contains(scope);
        }

        /**
         * Gets the pattern.
         *
         * @return the pattern
         */
        Pattern getPattern() {
            return pattern;
        }

        /**
         * Gets the replacement.
         *
         * @return the replacement
         */
        String getReplacement() {
            return replacement;
        }

        /**
         * Gets the description.
         *
         * @return the description
         */
        String getDescription() {
            return description;
        }
    }


    /**
     * A rule which reports a line.
     */
    static final class Check {
        private final Scope scope;
        private final Severity severity;
        private final Pattern pattern;
        private final String message;

        /**
         * Constructor for Check.
         *
         * @param scope the scope
         * @param severity the severity
         * @param regex the regular expression
         * @param message the message for the report
         */
        Check(Scope scope, Severity severity, String regex, String message) {
            this.scope = scope;
            this.severity = severity;
            this.pattern = Pattern.compile(regex);
            this.message = message;
        }

        /**
         * Checks whether the rule applies to a file.
         *
         * @param scopes the scopes of the file
         * @return true if it applies
         */
        boolean appliesTo(List<Scope> scopes) {
            return scopes.contains(scope);
        }

        /**
         * Gets the severity.
         *
         * @return the severity
         */
        Severity getSeverity() {
            return severity;
        }

        /**
         * Gets the pattern.
         *
         * @return the pattern
         */
        Pattern getPattern() {
            return pattern;
        }

        /**
         * Gets the message.
         *
         * @return the message
         */
        String getMessage() {
            return message;
        }
    }


    /**
     * A rewritten line.
     */
    static final class Change {
        private final Path file;
        private final int line;
        private final String before;
        private final String after;
        private final String description;

        /**
         * Constructor for Change.
         *
         * @param file the relative file path
         * @param line the line number
         * @param before the line before the change
         * @param after the line after the change
         * @param description the description
         */
        Change(Path file, int line, String before, String after, String description) {
            this.file = file;
            this.line = line;
            this.before = before;
            this.after = after;
            this.description = description;
        }

        /**
         * Gets the file.
         *
         * @return the relative file path
         */
        Path getFile() {
            return file;
        }

        /**
         * Gets the line number.
         *
         * @return the line number
         */
        int getLine() {
            return line;
        }

        /**
         * Gets the line before the change.
         *
         * @return the line
         */
        String getBefore() {
            return before;
        }

        /**
         * Gets the line after the change.
         *
         * @return the line
         */
        String getAfter() {
            return after;
        }

        /**
         * Gets the description.
         *
         * @return the description
         */
        String getDescription() {
            return description;
        }
    }


    /**
     * The result of a single service.
     */
    static final class ServiceResult {
        private final Path service;
        private final String version;
        private final List<Change> changes = new ArrayList<>();
        private final Map<Severity, Map<String, List<String>>> findings = new LinkedHashMap<>();
        private final List<String> drivers = new ArrayList<>();
        private String skipReason;
        private String warning;

        /**
         * Constructor for ServiceResult.
         *
         * @param service the service directory
         * @param version the Quarkus version before the migration
         */
        ServiceResult(Path service, String version) {
            this.service = service;
            this.version = version;
            for (Severity severity : Severity.values()) {
                findings.put(severity, new LinkedHashMap<>());
            }
        }

        /**
         * Marks the service as skipped.
         *
         * @param reason the reason
         */
        void skip(String reason) {
            this.skipReason = reason;
        }

        /**
         * Sets a warning for the whole service.
         *
         * @param warning the warning
         */
        void warn(String warning) {
            this.warning = warning;
        }

        /**
         * Gets the warning.
         *
         * @return the warning or null
         */
        String getWarning() {
            return warning;
        }

        /**
         * Adds a change.
         *
         * @param change the change
         */
        void addChange(Change change) {
            changes.add(change);
        }

        /**
         * Adds a finding, grouped by its message.
         *
         * @param severity the severity
         * @param message the message
         * @param file the relative file path
         * @param line the line number, 0 for a finding on the whole file
         * @param text the line content
         */
        void addFinding(Severity severity, String message, Path file, int line, String text) {
            String location;
            if (line > 0) {
                location = "`" + reportPath(file) + ":" + line + "` `" + code(text) + "`";
            } else {
                location = "`" + reportPath(file) + "`";
            }
            findings.get(severity).computeIfAbsent(message, key -> new ArrayList<>()).add(location);
        }

        /**
         * Adds a JDBC driver declared by the service.
         *
         * @param driver the driver
         */
        void addDriver(String driver) {
            if (!drivers.contains(driver)) {
                drivers.add(driver);
            }
        }

        /**
         * Gets the service directory.
         *
         * @return the service directory
         */
        Path getService() {
            return service;
        }

        /**
         * Gets the service name.
         *
         * @return the name of the service directory
         */
        String getName() {
            return service.toAbsolutePath().normalize().getFileName().toString();
        }

        /**
         * Gets the Quarkus version before the migration.
         *
         * @return the version
         */
        String getVersion() {
            return version;
        }

        /**
         * Gets the changes.
         *
         * @return the changes
         */
        List<Change> getChanges() {
            return changes;
        }

        /**
         * Gets the findings of a severity.
         *
         * @param severity the severity
         * @return the locations grouped by message
         */
        Map<String, List<String>> getFindings(Severity severity) {
            return findings.get(severity);
        }

        /**
         * Counts the findings of a severity.
         *
         * @param severity the severity
         * @return the number of locations
         */
        int count(Severity severity) {
            return findings.get(severity).values().stream().mapToInt(List::size).sum();
        }

        /**
         * Gets the JDBC drivers.
         *
         * @return the drivers
         */
        List<String> getDrivers() {
            return drivers;
        }

        /**
         * Gets the skip reason.
         *
         * @return the reason or null if the service was migrated
         */
        String getSkipReason() {
            return skipReason;
        }

        /**
         * Gets the status for the summary.
         *
         * @return the status
         */
        String getStatus() {
            if (skipReason != null) {
                return "skipped: " + skipReason;
            }
            String status = "ok";
            if (count(Severity.ACTION) > 0) {
                status = "manual action required";
            }
            if (warning != null) {
                status += " (see warning)";
            }
            return status;
        }
    }


    /**
     * A text file held in memory, written back in its original charset and line endings.
     */
    static final class SourceFile {
        private final Path path;
        private final Charset charset;
        private final List<Scope> scopes;
        private final List<String> lines;
        private final String original;

        /**
         * Constructor for SourceFile.
         *
         * @param path the path
         * @param charset the charset
         * @param content the content
         * @param scopes the scopes
         */
        private SourceFile(Path path, Charset charset, String content, List<Scope> scopes) {
            this.path = path;
            this.charset = charset;
            this.scopes = scopes;
            this.original = content;
            // split on \n only: a \r of a CRLF file stays at the end of the line and is written back as is
            this.lines = new ArrayList<>(List.of(content.split(NEWLINE, -1)));
        }

        /**
         * Reads a file as UTF-8, falling back to ISO-8859-1 for a file which is no valid UTF-8.
         *
         * @param path the path
         * @param scopes the scopes
         * @return the file
         * @throws IOException in case the file could not be read
         */
        static SourceFile read(Path path, Scope... scopes) throws IOException {
            byte[] bytes = Files.readAllBytes(path);
            try {
                String content = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes))
                        .toString();
                return new SourceFile(path, StandardCharsets.UTF_8, content, List.of(scopes));
            } catch (CharacterCodingException e) {
                return new SourceFile(path, StandardCharsets.ISO_8859_1, new String(bytes, StandardCharsets.ISO_8859_1), List.of(scopes));
            }
        }

        /**
         * Writes the file back if it has been changed.
         *
         * @throws IOException in case the file could not be written
         */
        void write() throws IOException {
            String content = String.join(NEWLINE, lines);
            if (!content.equals(original)) {
                Files.writeString(path, content, charset);
            }
        }

        /**
         * Gets the path.
         *
         * @return the path
         */
        Path getPath() {
            return path;
        }

        /**
         * Gets the scopes.
         *
         * @return the scopes
         */
        List<Scope> getScopes() {
            return scopes;
        }

        /**
         * Gets the lines, changes are written back by {@link #write()}.
         *
         * @return the lines
         */
        List<String> getLines() {
            return lines;
        }
    }
}
