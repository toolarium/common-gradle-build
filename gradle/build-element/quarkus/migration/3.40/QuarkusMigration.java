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
 * Migrates Quarkus services from the 3.20 LTS line to the 3.40 LTS line.
 *
 * <p>The tool rewrites the mechanical changes (Quarkus version, renamed artifacts, renamed or removed
 * configuration properties, moved classes) and reports every place which needs a manual decision
 * or a review because of a behaviour change. It follows the official Quarkus
 * migration guides after 3.20 up to 3.40 ({@code https://github.com/quarkusio/quarkus/wiki/Migration-Guides}).</p>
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
    public static final String DEFAULT_TARGET_VERSION = "3.40.2.1";

    /** The Quarkus line the rules start from: an older service is migrated with a warning. */
    public static final String SOURCE_LINE = "3.20";

    /** The Quarkus line the services are migrated to: a service on this line or newer is skipped. */
    public static final String TARGET_LINE = "3.40";

    private static final String GRADLE_PROPERTIES = "gradle.properties";
    private static final String MIGRATION_GUIDES = "https://github.com/quarkusio/quarkus/wiki/Migration-Guides";
    private static final String OPTION_APPLY = "--apply";
    private static final String OPTION_ALLOW_DIRTY = "--allow-dirty";
    private static final String OPTION_REPORT = "--report";
    private static final String OPTION_TARGET = "--target";
    private static final String OPTION_HELP = "--help";
    private static final String NEWLINE = "\n";
    private static final String SRC = "src";
    private static final String MAIN = "main";

    /** Optional profile prefix (also of a commented out entry) of a property line, group 1. */
    private static final String PROPERTY_PREFIX = "^(\\s*#?\\s*(?:%[\\w,-]+\\.)?)";

    /** Optional quoted name of a named datasource or persistence unit, group 2. */
    private static final String NAMED = "((?:\"[^\"]+\"\\.)?)";

    /** The key ends in front of the separator. */
    private static final String KEY_END = "(?=\\s*[=:])";

    private static final Pattern VERSION_LINE = Pattern.compile("^(\\s*quarkusPluginVersion\\s*=\\s*)(\\S+)(.*)$");
    private static final Pattern JDBC_DRIVER = Pattern.compile("io\\.quarkus:quarkus-jdbc-(postgresql|oracle|mysql|mariadb|mssql|db2)");
    private static final Pattern MAX_SIZE = Pattern.compile("^\\s*(?:%prod\\.)?quarkus\\.datasource\\.(?:\"[^\"]+\"\\.)?jdbc\\.max-size\\s*[=:]", Pattern.MULTILINE);
    private static final Pattern OBJECT_MAPPER_CUSTOMIZER = Pattern.compile("\\bObjectMapperCustomizer\\b");
    private static final Path MAIN_PROPERTIES = Paths.get("src/main/resources/application.properties");
    private static final Pattern TEST_LOG_FILE = Pattern.compile("^\\s*%test\\.quarkus\\.log\\.file\\.");
    private static final String TEST_LOG_ROTATE_ON_BOOT = "%test.quarkus.log.file.rotation.rotate-on-boot";
    private static final Pattern JSON_COLUMN = Pattern.compile("SqlTypes\\.JSON\\b|SqlTypes\\.JSON_ARRAY\\b");
    private static final Pattern DEFAULT_METHOD = Pattern.compile("^\\s*(?:public\\s+)?default\\s+[\\w<>\\[\\],.? ]+\\s+\\w+\\s*\\(");
    private static final Pattern INTERCEPTOR_BINDING = Pattern.compile("^\\s*@(?:[\\w.]+\\.)?(Transactional|ActivateRequestContext|RolesAllowed|PermitAll|DenyAll|Authenticated|PermissionsAllowed"
            + "|Retry|CircuitBreaker|Timeout|Fallback|Bulkhead|Counted|Timed|CacheResult|CacheInvalidate|CacheInvalidateAll|Lock|Logged)\\b");
    private static final Pattern ANNOTATION_OR_BLANK = Pattern.compile("^\\s*(@.*|//.*|)$");
    private static final Pattern INTERFACE = Pattern.compile("\\binterface\\s+\\w+");
    private static final Pattern LINE_VERSION = Pattern.compile("^(\\d+)\\.(\\d+)(?:\\.|$)");
    private static final Pattern METER_CALL = Pattern.compile("[rR]egistry\\(?\\)?\\.(counter|gauge|timer|summary)\\(");
    private static final Pattern METER_BUILDER = Pattern.compile("\\b(?:Counter|Gauge|Timer|DistributionSummary|LongTaskTimer|FunctionCounter|TimeGauge)\\.builder\\(");
    private static final Pattern STRING_CONSTANT = Pattern.compile("\\bstatic\\s+final\\s+String\\s+(\\w+)\\s*=\\s*\"([^\"]*)\"\\s*;");
    private static final Pattern STRING_LITERAL = Pattern.compile("^\"([^\"]*)\"$");
    private static final Pattern CONSTANT_REFERENCE = Pattern.compile("^(?:\\w+\\.)*([A-Z][A-Z0-9_]*)$");
    private static final Pattern TAG_CALL = Pattern.compile("\\.tag\\(\\s*(\"[^\"]*\"|[\\w.]+)\\s*,");
    private static final Pattern TAGS_CALL = Pattern.compile("\\.tags\\(");
    private static final String GAUGE = "gauge";
    private static final int MAX_STATEMENT_LINES = 15;

    private static final List<Rewrite> REWRITES = List.of(
            // gradle build files
            new Rewrite(Scope.GRADLE, "io\\.quarkus:quarkus-junit5(?=[-\"':])", "io.quarkus:quarkus-junit",
                    "JUnit 6: `quarkus-junit5*` artifacts renamed to `quarkus-junit*` (3.31)"),
            new Rewrite(Scope.GRADLE, "io\\.quarkus\\.junit5:junit5-virtual-threads", "io.quarkus.junit:junit-virtual-threads",
                    "JUnit 6: virtual threads test artifact renamed (3.31)"),
            new Rewrite(Scope.GRADLE, "org\\.hibernate\\.orm:hibernate-jpamodelgen", "org.hibernate.orm:hibernate-processor",
                    "Hibernate 7: annotation processor relocated (3.24)"),
            new Rewrite(Scope.GRADLE, "org\\.lz4:lz4-java", "at.yawk.lz4:lz4-java",
                    "lz4-java moved to a new group id, the old one is abandoned and vulnerable (3.31): check the version exists in the new group"),
            new Rewrite(Scope.GRADLE, "io\\.quarkus:quarkus-hibernate-panache-next(?=[-\"':])", "io.quarkus:quarkus-data-hibernate",
                    "Panache Next renamed to Quarkus Data (3.37)"),
            new Rewrite(Scope.GRADLE_AND_JAVA, "org\\.hibernate\\.jpamodelgen\\.JPAMetaModelEntityProcessor", "org.hibernate.processor.HibernateProcessor",
                    "Hibernate 7: annotation processor class renamed (3.24)"),

            // configuration properties
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.hibernate-orm\\." + NAMED + "database\\.generation\\.create-schemas" + KEY_END,
                    "$1quarkus.hibernate-orm.$2schema-management.create-schemas", "Hibernate ORM schema management property renamed (3.23)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.hibernate-orm\\." + NAMED + "database\\.generation\\.halt-on-error" + KEY_END,
                    "$1quarkus.hibernate-orm.$2schema-management.halt-on-error", "Hibernate ORM schema management property renamed (3.23)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.hibernate-orm\\." + NAMED + "database\\.generation" + KEY_END,
                    "$1quarkus.hibernate-orm.$2schema-management.strategy", "Hibernate ORM schema management property renamed (3.23)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "(quarkus\\.(?:log\\.(?:console|file|syslog|socket|handler\\.[\\w-]+\\.(?:\"[^\"]+\"|[\\w-]+))(?:\\.async)?"
                    + "|keycloak\\.policy-enforcer|snapstart|smallrye-health\\.ui|smallrye-graphql\\.ui|smallrye-openapi|swagger-ui))\\.enable" + KEY_END,
                    "$1$2.enabled", "`.enable` properties renamed to `.enabled` (3.26)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.http\\.cors" + KEY_END,
                    "$1quarkus.http.cors.enabled", "`quarkus.http.cors` removed, replaced by `quarkus.http.cors.enabled` (3.28)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.datasource\\." + NAMED + "jdbc\\.enable-metrics" + KEY_END,
                    "$1quarkus.datasource.$2jdbc.metrics.enabled", "`jdbc.enable-metrics` removed, replaced by `jdbc.metrics.enabled` (3.30)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.https\\.port" + KEY_END,
                    "$1quarkus.http.ssl-port", "`quarkus.https.port` removed, replaced by `quarkus.http.ssl-port` (3.31)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.https\\.test-port" + KEY_END,
                    "$1quarkus.http.test-ssl-port", "`quarkus.https.test-port` removed, replaced by `quarkus.http.test-ssl-port` (3.31)"),
            new Rewrite(Scope.PROPERTIES, PROPERTY_PREFIX + "quarkus\\.test\\.native-image-profile" + KEY_END,
                    "$1quarkus.test.integration-test-profile", "`quarkus.test.native-image-profile` removed (3.23)"),

            // java sources
            new Rewrite(Scope.JAVA, "io\\.quarkus\\.test\\.junit\\.mockito\\.InjectMock\\b", "io.quarkus.test.InjectMock",
                    "`io.quarkus.test.junit.mockito.InjectMock` removed (3.23)"),
            new Rewrite(Scope.JAVA, "io\\.quarkus\\.tls\\.runtime\\.(KeyStoreProvider|KeyStoreAndKeyCertOptions|TrustStoreProvider|TrustStoreAndTrustOptions)\\b",
                    "io.quarkus.tls.$1", "TLS registry provider classes moved to the SPI module (3.36)"),
            new Rewrite(Scope.JAVA, "io\\.quarkus\\.opentelemetry\\.runtime\\.tracing\\.intrumentation\\b",
                    "io.quarkus.opentelemetry.runtime.tracing.instrumentation", "OpenTelemetry package typo fixed (3.31)"));

    private static final List<Check> CHECKS = List.of(
            // gradle build files
            new Check(Scope.GRADLE, Severity.CHECK, "io\\.quarkus:quarkus-keycloak-authorization\\b",
                    "Path-based HTTP security (3.40): since 3.40.2.1 / 4.0.2.1 (CVE-2026-121844, CVE-2026-121840) a request with an ambiguous path (`.` or `..` after decoding, a backslash, `%2F` with matrix parameters) is answered with 400 before authentication: move such values (e.g. Windows paths) from path parameters to query parameters or the body"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "quarkus\\.http\\.auth\\.permission\\.[^.=:\\s]+\\.paths" + KEY_END,
                    "Path-based HTTP security (3.40): since 3.40.2.1 / 4.0.2.1 (CVE-2026-121844, CVE-2026-121840) a request with an ambiguous path (`.` or `..` after decoding, a backslash, `%2F` with matrix parameters) is answered with 400 before authentication: move such values (e.g. Windows paths) from path parameters to query parameters or the body"),
            new Check(Scope.GRADLE, Severity.ACTION, "quarkus-smallrye-metrics",
                    "SmallRye Metrics extension removed (3.31): migrate to `quarkus-micrometer`"),
            new Check(Scope.GRADLE, Severity.ACTION, "quarkus-(?:jdbc|flyway|hibernate-orm|devservices)-derby",
                    "Apache Derby support removed (3.30)"),
            new Check(Scope.GRADLE, Severity.ACTION, "group\\s*:\\s*[\"']org\\.lz4[\"']",
                    "lz4-java moved to the group id `at.yawk.lz4` (3.31): adapt the exclude"),
            new Check(Scope.GRADLE, Severity.CHECK, "\\bforce\\s*\\(?\\s*[\"']",
                    "Forced version: compare it with the version the 3.40 BOM manages, a force can downgrade it. A platform-managed transitive belongs in the central dependency management"),
            new Check(Scope.GRADLE, Severity.CHECK, "io\\.quarkus:quarkus-rest(?:-jackson|-jsonb)?[\"']",
                    "Quarkus REST: `@Transactional` no longer forces a worker thread, a blocking endpoint returning `Uni` needs `@Blocking` (3.35); "
                    + "`FileUpload#fileName()` is sanitized and may be null (3.38); `@JsonView` on a parameter only controls deserialization (3.21)"),
            new Check(Scope.GRADLE, Severity.CHECK, "quarkus-opentelemetry",
                    "OpenTelemetry semantic conventions renamed (3.30), `LateBoundSpanProcessor` removed (3.38): adapt dashboards and alerts"),
            new Check(Scope.GRADLE, Severity.CHECK, "testcontainers",
                    "Testcontainers 2: artifacts and packages renamed (3.31)"),

            // configuration properties
            new Check(Scope.PROPERTIES, Severity.ACTION, "quarkus\\.hibernate-orm\\.(?:\"[^\"]+\"\\.)?dialect\\.storage-engine" + KEY_END,
                    "Deprecated (3.26): use `quarkus.hibernate-orm.dialect.mysql.storage-engine` or `.mariadb.storage-engine`"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "^\\s*(?:%[\\w,-]+\\.)?quarkus\\.tls\\.(?!trust-all)",
                    "TLS registry accepts TLS 1.3 only by default (3.31): verify every peer of this configuration, otherwise set `quarkus.tls.protocols`"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "quarkus\\.http\\.host\\s*[=:]\\s*(?:localhost|127\\.0\\.0\\.1|\\[::1\\])",
                    "Host header validation is active for a localhost bind address (3.38): requests with another `Host` header get 400"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "quarkus\\.security\\.users\\.(?:file|embedded)\\.plain-text\\s*[=:]\\s*false",
                    "Elytron properties realm: default hash algorithm changed from md5 to sha512 (3.30)"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "quarkus\\.datasource\\.(?:\"[^\"]+\"\\.)?db-version" + KEY_END,
                    "Startup database version check (3.25), minimum PostgreSQL 14 (3.37): the value must not be lower than the real database"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "quarkus\\.hibernate-orm\\.(?:\"[^\"]+\"\\.)?active\\s*[=:]\\s*false",
                    "A deactivated persistence unit with an injected `Session`/`EntityManager` now fails at startup (3.29)"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "quarkus\\.kafka\\.devservices",
                    "Kafka Dev Services default provider changed from Redpanda to `upstream-kafka-native` (3.35)"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "quarkus\\.management\\.enabled\\s*[=:]\\s*true",
                    "Management interface CORS is configured separately under `quarkus.management.cors.*` (3.35)"),
            new Check(Scope.PROPERTIES, Severity.CHECK, "stork:",
                    "Stork is no longer pulled in by the REST client (3.22): declare `quarkus-smallrye-stork`"),

            // java sources (main)
            new Check(Scope.JAVA_MAIN, Severity.ACTION, "\\b[sS]ession\\(?\\)?\\.(?:save|saveOrUpdate|update|delete|load)\\(",
                    "Hibernate 7 removed this `Session` method (3.24): save→persist, update/saveOrUpdate→merge (continue with the returned instance), delete→remove, load→getReference/find"),
            new Check(Scope.JAVA_MAIN, Severity.ACTION, "import\\s+org\\.hibernate\\.annotations\\.(?:Where|WhereJoinTable|Table|Index|IndexColumn|OrderBy|Columns|Proxy)\\s*;",
                    "Hibernate 7 removed this annotation (3.24/3.35): use `@SQLRestriction`, `@SQLJoinTableRestriction`, the JPA `@Table`/`@Index`/`@OrderColumn`, `@SQLOrder` or `@ConcreteProxy`"),
            new Check(Scope.JAVA, Severity.ACTION, "QuarkusTransaction\\.isActive\\(\\)",
                    "`QuarkusTransaction.isActive()` is deprecated (3.22): use `QuarkusTransaction.getStatus()`"),
            new Check(Scope.JAVA, Severity.ACTION, "System\\.getProperty\\(\\s*\"(?:quarkus\\.http\\.(?:test-)?(?:ssl-)?port|test\\.url)\"",
                    "No longer a system property (3.31): use the Quarkus config or inject `io.quarkus.vertx.http.HttpServer`"),
            new Check(Scope.JAVA_MAIN, Severity.ACTION, "\\bLateBoundSpanProcessor\\b",
                    "`LateBoundSpanProcessor` removed (3.38): use `SpanProcessorCustomizer`"),
            new Check(Scope.JAVA_MAIN, Severity.ACTION, "(?i)\"\\s*from\\s+\\w+\\s+\\w+\\s+(?:left\\s+|right\\s+|inner\\s+)?(?:outer\\s+)?join\\s+(?!fetch)",
                    "Hibernate 7 rejects a query with a join but without `select` (3.24): add a `select` or use `join fetch`"),
            new Check(Scope.JAVA_MAIN, Severity.CHECK, "import\\s+org\\.hibernate\\.annotations\\.(?:Cascade|CascadeType)\\s*;",
                    "Hibernate `@Cascade` is deprecated (3.24): use the JPA `cascade` attribute"),
            new Check(Scope.JAVA_MAIN, Severity.CHECK, "\\bcreateNativeQuery\\(",
                    "Native queries return `java.time` instead of `java.sql` types for date/time columns (3.24)"),
            new Check(Scope.JAVA_MAIN, Severity.CHECK, "\\bgetSingleResult(?:OrNull)?\\(",
                    "`getSingleResult()` always throws when the query returns more than one row (3.35)"),
            new Check(Scope.JAVA_MAIN, Severity.CHECK, "\\b(?:QueryTimeoutException|LockTimeoutException)\\b",
                    "A timeout in a transaction marked for rollback throws `PersistenceException` instead (3.35)"),
            new Check(Scope.JAVA_MAIN, Severity.CHECK, "(?i)\"[^\"]*\\b(?:current date|local date)\\b",
                    "On Oracle HQL `current date`/`local date` translate to `trunc(current_date)`, the time part is zeroed (3.37)"),
            new Check(Scope.JAVA_MAIN, Severity.CHECK, "implements\\s+(?:[\\w.<>, ]+,\\s*)?(?:[\\w.]+\\.)?(?:UserType|CompositeUserType|UserCollectionType|JdbcType|BasicJavaType"
                    + "|JavaType|MutabilityPlan|IdentifierGenerator|BeforeExecutionGenerator|OnExecutionGenerator|EmbeddableInstantiator)\\b",
                    "Hibernate component: can no longer be a CDI bean, `UserType` signatures changed (3.24)"),
            new Check(Scope.JAVA_MAIN, Severity.CHECK, "\\bStatelessSession\\b",
                    "`StatelessSession` ignores `quarkus.hibernate-orm.jdbc.statement-batch-size` (3.24): use `insertMultiple()` etc."),
            new Check(Scope.JAVA_MAIN, Severity.CHECK, "@PermissionChecker\\b",
                    "Security interceptors run before the transaction interceptor (3.31): a checker reading the database needs its own `@Transactional`"),
            new Check(Scope.JAVA_MAIN, Severity.CHECK, "\\bFileUpload\\b.*\\b(?:fileName|getFileName)\\(",
                    "`FileUpload#fileName()` is sanitized and may return null (3.38)"),
            new Check(Scope.JAVA_MAIN, Severity.CHECK, "io\\.quarkus\\.hibernate\\.panache\\b",
                    "Panache Next is Quarkus Data, packages and types renamed (3.37/3.39)"),

            // java sources (test)
            new Check(Scope.JAVA, Severity.CHECK, "@Quarkus(?:Main)?IntegrationTest\\b",
                    "`QuarkusTestProfile#getConfigOverrides` now wins over `QuarkusTestResourceLifecycleManager#start()` (3.38)"),
            new Check(Scope.JAVA, Severity.CHECK, "import\\s+org\\.testcontainers\\.",
                    "Testcontainers 2: packages renamed (3.31)"));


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
                + "  --target       the target Quarkus version (default: " + DEFAULT_TARGET_VERSION + ")" + NEWLINE;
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

        List<SourceFile> files = collectFiles(service);
        for (SourceFile file : files) {
            migrateFile(result, file);
            if (MAIN_PROPERTIES.equals(service.relativize(file.getPath()))) {
                addTestLogRotateOnBoot(result, file);
            }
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
     */
    private void migrateFile(ServiceResult result, SourceFile file) {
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

            for (Check check : CHECKS) {
                if (check.appliesTo(file.getScopes()) && check.getPattern().matcher(migrated).find()) {
                    result.addFinding(check.getSeverity(), check.getMessage(), relative, i + 1, migrated);
                }
            }
        }

        if (file.getScopes().contains(Scope.JAVA_MAIN)) {
            checkDefaultMethods(result, relative, file.getLines());
            collectMeters(result, relative, file.getLines());
        }
    }


    /**
     * Adds {@code %test.quarkus.log.file.rotation.rotate-on-boot = false} after the last test log file setting: a
     * service which writes a log file in its tests keeps one file instead of rotating it on every Quarkus start. Only
     * if the service writes a log file in its tests and the setting is not there yet (also not commented out).
     *
     * @param result the service result
     * @param file the src/main/resources/application.properties of the service
     */
    private void addTestLogRotateOnBoot(ServiceResult result, SourceFile file) {
        List<String> lines = file.getLines();
        int last = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(TEST_LOG_ROTATE_ON_BOOT)) {
                return;
            }
            if (TEST_LOG_FILE.matcher(lines.get(i)).find()) {
                last = i;
            }
        }
        if (last < 0) {
            return;
        }

        // same style as the line before: separator and line ending
        String previous = lines.get(last);
        String separator = previous.matches("^[^=]*\\s=\\s.*") ? " = " : "=";
        String setting = TEST_LOG_ROTATE_ON_BOOT + separator + "false";
        lines.add(last + 1, previous.endsWith("\r") ? setting + "\r" : setting);
        result.addChange(new Change(MAIN_PROPERTIES, last + 2, "", setting,
                "Test log file: keep one file, no rotation on every Quarkus start"));
    }


    /**
     * Collects the meter registrations of a file with their name and tag keys. Since 3.34 the Prometheus registry
     * throws when the same meter name is registered with different tag keys, see {@link #checkMeters(ServiceResult)}.
     *
     * @param result the service result
     * @param relative the relative file path
     * @param lines the lines of the file
     */
    private void collectMeters(ServiceResult result, Path relative, List<String> lines) {
        Map<String, String> constants = new LinkedHashMap<>();
        for (String line : lines) {
            Matcher constant = STRING_CONSTANT.matcher(line);
            while (constant.find()) {
                constants.put(constant.group(1), constant.group(2));
            }
        }

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);

            Matcher call = METER_CALL.matcher(line);
            while (call.find()) {
                List<String> arguments = arguments(line, call.end());
                if (!arguments.isEmpty()) {
                    String name = resolve(arguments.get(0), constants);
                    result.addMeter(new Meter(name, tagKeys(call.group(1), arguments, constants), relative, i + 1, line));
                }
            }

            Matcher builder = METER_BUILDER.matcher(line);
            if (builder.find()) {
                List<String> arguments = arguments(line, builder.end());
                if (!arguments.isEmpty()) {
                    String statement = statement(lines, i);
                    List<String> keys = null;
                    if (!TAGS_CALL.matcher(statement).find()) {
                        keys = new ArrayList<>();
                        Matcher tag = TAG_CALL.matcher(statement);
                        while (tag.find() && keys != null) {
                            String key = resolve(tag.group(1), constants);
                            if (key == null) {
                                keys = null;
                            } else {
                                keys.add(key);
                            }
                        }
                    }
                    result.addMeter(new Meter(resolve(arguments.get(0), constants), sorted(keys), relative, i + 1, line));
                }
            }
        }
    }


    /**
     * Determines the tag keys of a registry call like {@code counter(name, "k1", v1, "k2", v2)}.
     *
     * @param type counter, gauge, timer or summary
     * @param arguments the arguments, the last one is null if the call does not end on the line
     * @param constants the string constants of the file
     * @return the sorted tag keys or null if they can not be determined
     */
    private static List<String> tagKeys(String type, List<String> arguments, Map<String, String> constants) {
        if (arguments.contains(null)) {
            return null;
        }

        if (GAUGE.equals(type)) {
            // gauge(name, number), gauge(name, obj, function), gauge(name, tags, ...)
            if (arguments.size() == 2) {
                return List.of();
            }
            String third = arguments.get(2);
            if (arguments.size() == 3 && (third.contains("->") || third.contains("::"))) {
                return List.of();
            }
            return null;
        }

        // counter(name, String... keyValues) or counter(name, Iterable<Tag>)
        List<String> keyValues = arguments.subList(1, arguments.size());
        if (keyValues.size() % 2 != 0) {
            return null;
        }

        List<String> keys = new ArrayList<>();
        for (int i = 0; i < keyValues.size(); i += 2) {
            String key = resolve(keyValues.get(i), constants);
            if (key == null) {
                return null;
            }
            keys.add(key);
        }
        return sorted(keys);
    }


    /**
     * Splits the arguments of a call which starts behind the opening parenthesis.
     *
     * @param line the line
     * @param start the index behind the opening parenthesis
     * @return the trimmed arguments; a last null element marks a call which does not end on the line
     */
    static List<String> arguments(String line, int start) {
        List<String> arguments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;
        boolean inString = false;

        for (int i = start; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inString) {
                current.append(c);
                if (c == '\\' && i + 1 < line.length()) {
                    i++;
                    current.append(line.charAt(i));
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
                current.append(c);
            } else if (c == '(' || c == '{' || c == '[') {
                depth++;
                current.append(c);
            } else if ((c == ')' || c == '}' || c == ']') && depth > 0) {
                depth--;
                current.append(c);
            } else if (c == ')') {
                if (!current.toString().isBlank() || !arguments.isEmpty()) {
                    arguments.add(current.toString().trim());
                }
                return arguments;
            } else if (c == ',' && depth == 0) {
                arguments.add(current.toString().trim());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }

        // the call continues on the next line: keep the complete arguments, mark the rest as unknown
        arguments.add(null);
        return arguments;
    }


    /**
     * Resolves a string literal or a string constant of the file.
     *
     * @param argument the argument
     * @param constants the string constants of the file
     * @return the value, a placeholder for a constant of another class, or null if it can not be resolved
     */
    static String resolve(String argument, Map<String, String> constants) {
        if (argument == null) {
            return null;
        }

        Matcher literal = STRING_LITERAL.matcher(argument);
        if (literal.matches()) {
            return literal.group(1);
        }

        Matcher constant = CONSTANT_REFERENCE.matcher(argument);
        if (constant.matches()) {
            String value = constants.get(constant.group(1));
            if (value != null) {
                return value;
            }
            return "<" + constant.group(1) + ">";
        }
        return null;
    }


    /**
     * Joins the lines of a statement starting at a line until its terminating semicolon.
     *
     * @param lines the lines
     * @param start the first line
     * @return the statement
     */
    private static String statement(List<String> lines, int start) {
        StringBuilder statement = new StringBuilder();
        for (int i = start; i < lines.size() && i < start + MAX_STATEMENT_LINES; i++) {
            statement.append(lines.get(i)).append(' ');
            if (lines.get(i).contains(";")) {
                break;
            }
        }
        return statement.toString();
    }


    /**
     * Sorts tag keys.
     *
     * @param keys the keys or null
     * @return the sorted keys or null
     */
    private static List<String> sorted(List<String> keys) {
        if (keys == null) {
            return null;
        }
        return keys.stream().sorted().distinct().collect(Collectors.toList());
    }


    /**
     * Reports meter names registered with different tag keys, which throws since 3.34.
     *
     * @param result the service result
     */
    private void checkMeters(ServiceResult result) {
        Map<String, List<Meter>> byName = result.getMeters().stream()
                .filter(meter -> meter.name() != null)
                .collect(Collectors.groupingBy(Meter::name, LinkedHashMap::new, Collectors.toList()));

        for (Map.Entry<String, List<Meter>> entry : byName.entrySet()) {
            List<Meter> meters = entry.getValue();
            long keySets = meters.stream().map(Meter::keys).filter(keys -> keys != null).distinct().count();
            boolean unknown = meters.stream().anyMatch(meter -> meter.keys() == null);

            Severity severity = null;
            String message = null;
            if (keySets > 1) {
                severity = Severity.ACTION;
                message = "Meter `" + entry.getKey() + "` is registered with different tag keys, this throws since 3.34: use one tag set per meter name";
            } else if (unknown && meters.size() > 1) {
                severity = Severity.CHECK;
                message = "Meter `" + entry.getKey() + "` is registered more than once and its tag keys could not be determined: "
                        + "different tag keys throw since 3.34";
            }

            if (severity != null) {
                for (Meter meter : meters) {
                    String keys = "  // tags unknown";
                    if (meter.keys() != null) {
                        keys = "  // tags " + meter.keys();
                    }
                    result.addFinding(severity, message, meter.file(), meter.line(), meter.text().strip() + keys);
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
     * Reports method-level interceptor bindings on default interface methods, which are applied since 3.37.
     *
     * @param result the service result
     * @param relative the relative file path
     * @param lines the lines of the file
     */
    private void checkDefaultMethods(ServiceResult result, Path relative, List<String> lines) {
        if (lines.stream().noneMatch(line -> INTERFACE.matcher(line).find())) {
            return;
        }

        for (int i = 0; i < lines.size(); i++) {
            if (!DEFAULT_METHOD.matcher(lines.get(i)).find()) {
                continue;
            }

            for (int j = i - 1; j >= 0 && ANNOTATION_OR_BLANK.matcher(lines.get(j)).matches(); j--) {
                if (INTERCEPTOR_BINDING.matcher(lines.get(j)).find()) {
                    result.addFinding(Severity.CHECK, "Interceptor bindings on default interface methods are applied now, they were ignored before (3.37)",
                            relative, j + 1, lines.get(j));
                }
            }
        }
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
        String mainJava = joinScope(files, Scope.JAVA_MAIN);

        checkMeters(result);

        Matcher driver = JDBC_DRIVER.matcher(gradle);
        while (driver.find()) {
            result.addDriver(driver.group(1));
        }

        if (!result.getDrivers().isEmpty() && !MAX_SIZE.matcher(mainProperties).find()) {
            result.addFinding(Severity.ACTION, "The default pool `max-size` rose from 20 to 50 (3.31): set `%prod.quarkus.datasource.jdbc.max-size=${DATABASE_JDBC_MAXSIZE:10}`",
                    Paths.get("src/main/resources/application.properties"), 0, "");
        }

        if (OBJECT_MAPPER_CUSTOMIZER.matcher(mainJava).find() && JSON_COLUMN.matcher(mainJava).find()) {
            result.addFinding(Severity.ACTION, "JSON column with a customized REST `ObjectMapper` fails at startup (3.26): "
                    + "set `quarkus.hibernate-orm.mapping.format.global=ignore` or provide a `@JsonFormat` `FormatMapper`", Paths.get(SRC), 0, "");
        }

        Path service = result.getService();
        for (String name : List.of("src/main/resources/import.sql", "src/main/resources/application.yaml", "src/main/resources/application.yml")) {
            if (Files.exists(service.resolve(name))) {
                if (name.endsWith(".sql")) {
                    result.addFinding(Severity.CHECK, "`import.sql` is executed even without entities (3.37)", Paths.get(name), 0, "");
                } else {
                    result.addFinding(Severity.ACTION, "YAML configuration is not migrated by this tool: apply the property renames of the Quarkus migration guides manually", Paths.get(name), 0, "");
                }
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
        Path properties = directory.resolve(GRADLE_PROPERTIES);
        if (!Files.isRegularFile(properties)) {
            return null;
        }

        for (String line : SourceFile.read(properties).getLines()) {
            Matcher matcher = VERSION_LINE.matcher(line);
            if (matcher.matches()) {
                return matcher.group(2);
            }
        }
        return null;
    }


    /**
     * Parses the line (major and minor version) of a Quarkus version.
     *
     * @param version the version, e.g. 3.20.6.2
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
        report.append("1. Run `cb` and fix compile errors, startup failures (Hibernate mapping validation) and failing tests.").append(NEWLINE);
        if (!result.getDrivers().isEmpty()) {
            report.append("2. Verify startup, Liquibase and the test suite against the real database(s): ")
                  .append(String.join(", ", result.getDrivers())).append('.').append(NEWLINE);
        } else {
            report.append("2. Verify the service in a deployed environment.").append(NEWLINE);
        }
        report.append("3. Verify outbound TLS connections: the TLS registry accepts TLS 1.3 only by default (3.31).").append(NEWLINE);
        report.append("4. Add a CHANGELOG entry, e.g. `- Quarkus upgraded to ").append(targetVersion).append(" (LTS).`").append(NEWLINE);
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
     * A meter registration.
     *
     * @param name the meter name, null if it can not be resolved
     * @param keys the sorted tag keys, null if they can not be determined
     * @param file the relative file path
     * @param line the line number
     * @param text the line content
     */
    record Meter(String name, List<String> keys, Path file, int line, String text) {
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
        private final List<Meter> meters = new ArrayList<>();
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
         * Adds a meter registration.
         *
         * @param meter the meter registration
         */
        void addMeter(Meter meter) {
            meters.add(meter);
        }

        /**
         * Gets the meter registrations.
         *
         * @return the meter registrations
         */
        List<Meter> getMeters() {
            return meters;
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
