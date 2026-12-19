/*
 * QuarkusMigrationLauncher.java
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
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;


/**
 * Selects the Quarkus migrations up to a target line and runs them one after the other.
 *
 * <p>Every migration lives in its own directory named after the Quarkus line it migrates to, e.g.
 * {@code 3.40/QuarkusMigration.java}. The launcher reads the Quarkus version of every service first:</p>
 * <ul>
 *   <li>a service on the target line or newer is not migrated ("nothing to migrate")</li>
 *   <li>a service older than the target line runs every available migration above its version up to the
 *       target, e.g. a 3.20 service with target 4.0 runs 3.40 and then 4.0</li>
 * </ul>
 *
 * <p>The target version is the first argument which looks like a version and is not the value of an option:</p>
 * <ul>
 *   <li>{@code 3.40}, {@code 4.0} - the migration to exactly this line</li>
 *   <li>{@code 4} - the migration to the newest line of this major version</li>
 *   <li>{@code 3.40.1.2} - the migration to the line {@code 3.40}, with {@code --target 3.40.1.2}</li>
 *   <li>none - the migration to {@value #DEFAULT_LINE}</li>
 * </ul>
 *
 * <p>With {@code --apply} the uncommitted git changes are checked once before the first migration, the migrations
 * then write one after the other. A dry run of a chain applies the earlier migrations to a temporary copy of the
 * service, so the later ones report on the migrated state. It is started by the build ({@code validateQuarkusVersion}
 * in {@code gradle/quarkus.gradle}) or by hand with the Java source launcher; both pass the migration directory as
 * system property {@value #HOME_PROPERTY}.</p>
 */
public final class QuarkusMigrationLauncher {

    /** The system property with the directory which contains the migrations. */
    public static final String HOME_PROPERTY = "quarkus.migration.home";

    /** The source file of a migration, inside its line directory. */
    public static final String MIGRATION_FILE = "QuarkusMigration.java";

    /** The target line without a version argument. */
    public static final String DEFAULT_LINE = "3.40";

    private static final int EXIT_USAGE = 2;
    private static final int EXIT_FAILURE = 1;
    private static final String OPTION_APPLY = "--apply";
    private static final String OPTION_ALLOW_DIRTY = "--allow-dirty";
    private static final String OPTION_REPORT = "--report";
    private static final String OPTION_TARGET = "--target";
    private static final String OPTION_HELP = "--help";
    private static final String NEWLINE = "\n";
    private static final String DOT = ".";
    private static final String ARROW = " → ";
    private static final String GRADLE_PROPERTIES = "gradle.properties";
    private static final Set<String> NOT_COPIED = Set.of("build", ".gradle", ".git", "node_modules");
    private static final Pattern LINE_DIRECTORY = Pattern.compile("(\\d+)\\.(\\d+)");
    private static final Pattern VERSION = Pattern.compile("(\\d+)(?:\\.(\\d+)((?:\\.\\d+){1,2})?)?");
    private static final Pattern LINE_VERSION = Pattern.compile("^(\\d+)\\.(\\d+)(?:\\.|$)");
    private static final Pattern VERSION_LINE = Pattern.compile("^\\s*quarkusPluginVersion\\s*=\\s*(\\S+)");

    private final List<String> lines;


    /**
     * Constructor.
     *
     * @param lines the available migration lines, sorted ascending
     */
    QuarkusMigrationLauncher(List<String> lines) {
        this.lines = lines;
    }


    /**
     * Main entry point.
     *
     * @param args the command line arguments, see {@link #usage(List)}
     */
    public static void main(String[] args) {
        String home = System.getProperty(HOME_PROPERTY);
        if (home == null || home.isBlank()) {
            System.err.println("The system property " + HOME_PROPERTY + " is not set: java -D" + HOME_PROPERTY + "=<gradle/build-element/quarkus/migration> QuarkusMigrationLauncher.java ...");
            System.exit(EXIT_USAGE);
        }

        Path homeDirectory = Paths.get(home);
        try {
            List<String> lines = availableLines(homeDirectory);
            QuarkusMigrationLauncher launcher = new QuarkusMigrationLauncher(lines);

            Options options;
            try {
                options = launcher.parse(args);
            } catch (IllegalArgumentException e) {
                System.err.println(e.getMessage());
                System.err.println();
                System.err.println(usage(lines));
                System.exit(EXIT_USAGE);
                return;
            }

            if (options == null) {
                System.out.println(usage(lines));
                System.exit(EXIT_USAGE);
                return;
            }

            System.exit(launcher.run(homeDirectory, options));
        } catch (IOException e) {
            System.err.println("Migration failed: " + e.getMessage());
            System.exit(EXIT_FAILURE);
        }
    }


    /**
     * Returns the usage text.
     *
     * @param lines the available migration lines
     * @return the usage text
     */
    public static String usage(List<String> lines) {
        String available = "none";
        if (!lines.isEmpty()) {
            available = String.join(", ", lines);
        }

        return "Usage: quarkus-migration [<version>] [--apply] [--allow-dirty] [--report <file>] [--target <version>] [<dir>...]" + NEWLINE
                + NEWLINE
                + "Migrates every Quarkus service older than the target line, through all migrations up to the target." + NEWLINE
                + "A service on the target line or newer is left as it is." + NEWLINE
                + NEWLINE
                + "  <version>      the Quarkus line to migrate to: a line (3.40, 4.0), a major version (4: its newest line)" + NEWLINE
                + "                 or an exact version (3.40.1.2: the line 3.40 with --target 3.40.1.2)" + NEWLINE
                + "                 (default: " + DEFAULT_LINE + "; a directory with such a name is passed as ./<name>)" + NEWLINE
                + "  <dir>          a service or a directory whose sub directories are services (default: .)" + NEWLINE
                + "  --apply        write the changes (default: dry run, nothing is written)" + NEWLINE
                + "  --allow-dirty  also migrate services with uncommitted git changes" + NEWLINE
                + "  --report       additionally write the markdown report to <file>" + NEWLINE
                + "  --target       the exact Quarkus version of the target line (default: the one of the migration)" + NEWLINE
                + NEWLINE
                + "Available migrations: " + available + NEWLINE;
    }


    /**
     * Returns the migration lines in a directory: the sub directories named {@code <major>.<minor>}
     * which contain a {@value #MIGRATION_FILE}, sorted ascending by version.
     *
     * @param homeDirectory the directory which contains the migrations
     * @return the available lines
     * @throws IOException in case the directory can not be read
     */
    static List<String> availableLines(Path homeDirectory) throws IOException {
        try (Stream<Path> stream = Files.list(homeDirectory)) {
            return stream
                    .filter(p -> Files.isRegularFile(p.resolve(MIGRATION_FILE)))
                    .map(p -> p.getFileName().toString())
                    .filter(name -> LINE_DIRECTORY.matcher(name).matches())
                    .sorted(Comparator.comparing(QuarkusMigrationLauncher::parseLine, QuarkusMigrationLauncher::compareLines))
                    .collect(Collectors.toList());
        }
    }


    /**
     * Parses the command line arguments.
     *
     * @param args the command line arguments
     * @return the options, or {@code null} when the usage was requested
     * @throws IllegalArgumentException in case of an unknown option, or an unknown or ambiguous target version
     */
    Options parse(String[] args) {
        Options options = new Options();
        String requested = null;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (OPTION_HELP.equals(arg)) {
                return null;
            } else if (OPTION_APPLY.equals(arg)) {
                options.apply = true;
            } else if (OPTION_ALLOW_DIRTY.equals(arg)) {
                options.allowDirty = true;
            } else if (OPTION_REPORT.equals(arg) && i + 1 < args.length) {
                i++;
                options.reportFile = Paths.get(args[i]);
            } else if (OPTION_TARGET.equals(arg) && i + 1 < args.length) {
                i++;
                options.exactTarget = args[i];
            } else if (arg.startsWith("-")) {
                throw new IllegalArgumentException("Unknown option: " + arg);
            } else if (VERSION.matcher(arg).matches()) {
                if (requested != null) {
                    throw new IllegalArgumentException("Only one target version can be given: " + requested + ", " + arg);
                }
                requested = arg;
            } else {
                options.directories.add(Paths.get(arg));
            }
        }

        if (options.directories.isEmpty()) {
            options.directories.add(Paths.get(DOT));
        }

        if (requested == null) {
            requested = DEFAULT_LINE;
        }

        Matcher matcher = VERSION.matcher(requested);
        matcher.matches();
        if (matcher.group(2) == null) {
            options.targetLine = newestLineOfMajor(matcher.group(1), requested);
        } else {
            options.targetLine = matcher.group(1) + DOT + matcher.group(2);
            if (!lines.contains(options.targetLine)) {
                throw new IllegalArgumentException("No migration to Quarkus " + options.targetLine + " available (available: " + String.join(", ", lines) + ").");
            }
        }

        if (matcher.group(3) != null) {
            if (options.exactTarget != null && !options.exactTarget.equals(requested)) {
                throw new IllegalArgumentException("The version " + requested + " contradicts " + OPTION_TARGET + " " + options.exactTarget + ".");
            }
            options.exactTarget = requested;
        }

        if (options.exactTarget != null) {
            int[] exactLine = parseLine(options.exactTarget);
            if (exactLine == null || compareLines(exactLine, parseLine(options.targetLine)) != 0) {
                throw new IllegalArgumentException(OPTION_TARGET + " " + options.exactTarget + " is not on the target line " + options.targetLine + ".");
            }
        }
        return options;
    }


    /**
     * Plans and runs the migrations.
     *
     * @param homeDirectory the directory which contains the migrations
     * @param options the options
     * @return the exit code
     * @throws IOException in case a service could not be read or copied
     */
    int run(Path homeDirectory, Options options) throws IOException {
        List<Service> services = new ArrayList<>();
        for (Path directory : options.directories) {
            for (Path path : discover(directory)) {
                services.add(plan(path, options));
            }
        }

        StringBuilder report = new StringBuilder(summary(services, options));
        System.out.print(report);

        int exitCode = 0;
        if (services.stream().anyMatch(service -> !service.steps.isEmpty())) {
            Path workDirectory = null;
            try {
                if (!options.apply && services.stream().anyMatch(service -> service.steps.size() > 1)) {
                    workDirectory = Files.createTempDirectory("quarkus-migration");
                    prepareCopies(services, workDirectory);
                }
                exitCode = runSteps(homeDirectory, services, options, report);
            } finally {
                if (workDirectory != null) {
                    delete(workDirectory);
                }
            }
        }

        if (options.reportFile != null) {
            Files.writeString(options.reportFile, report.toString(), StandardCharsets.UTF_8);
            System.out.println("Report written to " + options.reportFile.toAbsolutePath());
        }
        return exitCode;
    }


    /**
     * Runs the migrations line by line, each one on the services which need it.
     *
     * @param homeDirectory the directory which contains the migrations
     * @param services the planned services
     * @param options the options
     * @param report receives the reports of the migrations
     * @return the exit code
     * @throws IOException in case a migration could not be started
     */
    private int runSteps(Path homeDirectory, List<Service> services, Options options, StringBuilder report) throws IOException {
        int exitCode = 0;
        for (String line : lines) {
            List<Service> stepServices = services.stream().filter(service -> service.steps.contains(line)).collect(Collectors.toList());
            if (stepServices.isEmpty()) {
                continue;
            }

            Path migration = homeDirectory.resolve(line).resolve(MIGRATION_FILE);
            List<String> arguments = new ArrayList<>();
            if (options.apply) {
                arguments.add(OPTION_APPLY);
            }
            // uncommitted changes are checked once before the first migration, a later one finds the changes of the earlier
            arguments.add(OPTION_ALLOW_DIRTY);
            if (line.equals(options.targetLine) && options.exactTarget != null) {
                arguments.add(OPTION_TARGET);
                arguments.add(options.exactTarget);
            }
            for (Service service : stepServices) {
                arguments.add(service.workPath().toString());
            }

            System.err.println("Quarkus migration to " + line + " (" + migration + ")");
            Result result = migrate(migration, arguments);
            String stepReport = NEWLINE + "---" + NEWLINE + NEWLINE + result.output();
            System.out.print(stepReport);
            report.append(stepReport);
            if (result.exitCode() != 0) {
                System.err.println("The migration to " + line + " failed with exit code " + result.exitCode() + ", the later migrations are not run.");
                return result.exitCode();
            }

            // dry run of a chain: apply this migration to the copies which have a later migration
            List<String> copies = stepServices.stream()
                    .filter(service -> service.copy != null && !line.equals(service.steps.get(service.steps.size() - 1)))
                    .map(service -> service.copy.toString())
                    .collect(Collectors.toList());
            if (!copies.isEmpty()) {
                List<String> applyArguments = new ArrayList<>(List.of(OPTION_APPLY, OPTION_ALLOW_DIRTY));
                applyArguments.addAll(copies);
                Result applied = migrate(migration, applyArguments);
                if (applied.exitCode() != 0) {
                    System.err.print(applied.output());
                    exitCode = applied.exitCode();
                }
            }
        }
        return exitCode;
    }


    /**
     * Plans the migration of a service.
     *
     * @param path the service directory
     * @param options the options
     * @return the planned service
     * @throws IOException in case the service could not be read
     */
    Service plan(Path path, Options options) throws IOException {
        Service service = new Service(path, readVersion(path));
        int[] line = parseLine(service.version);
        int[] target = parseLine(options.targetLine);
        if (line == null) {
            service.status = "skipped: the Quarkus version " + service.version + " can not be read";
        } else if (compareLines(line, target) >= 0) {
            service.status = "already on Quarkus " + service.version + " (target " + options.targetLine + "), nothing to migrate";
        } else if (options.apply && !options.allowDirty && isDirty(path)) {
            service.status = "skipped: uncommitted changes, commit or stash them first (or use " + OPTION_ALLOW_DIRTY + ")";
        } else {
            for (String candidate : lines) {
                int[] candidateLine = parseLine(candidate);
                if (compareLines(candidateLine, line) > 0 && compareLines(candidateLine, target) <= 0) {
                    service.steps.add(candidate);
                }
            }
            service.status = "migrate";
        }
        return service;
    }


    /**
     * Creates the summary of the planned migrations.
     *
     * @param services the planned services
     * @param options the options
     * @return the markdown summary
     */
    private static String summary(List<Service> services, Options options) {
        StringBuilder summary = new StringBuilder();
        String target = options.targetLine;
        if (options.exactTarget != null) {
            target = options.exactTarget;
        }
        summary.append("# Quarkus migration to ").append(target).append(NEWLINE).append(NEWLINE);
        if (options.apply) {
            summary.append("Mode: **apply**").append(NEWLINE).append(NEWLINE);
        } else {
            summary.append("Mode: **dry run** — nothing is written, rerun with `").append(OPTION_APPLY).append("`.").append(NEWLINE).append(NEWLINE);
        }

        if (services.isEmpty()) {
            summary.append("No Quarkus service found.").append(NEWLINE);
            return summary.toString();
        }

        summary.append("| Service | Quarkus | Migrations | Status |").append(NEWLINE);
        summary.append("|---|---|---|---|").append(NEWLINE);
        for (Service service : services) {
            String steps = "–";
            if (!service.steps.isEmpty()) {
                steps = service.version + ARROW + String.join(ARROW, service.steps);
            }
            summary.append("| ").append(service.name())
                   .append(" | ").append(service.version)
                   .append(" | ").append(steps)
                   .append(" | ").append(service.status)
                   .append(" |").append(NEWLINE);
        }

        if (services.stream().allMatch(service -> service.steps.isEmpty())) {
            summary.append(NEWLINE).append("Nothing to migrate.").append(NEWLINE);
        }
        return summary.toString();
    }


    /**
     * Copies the services which run more than one migration in a dry run, so a later migration sees the result of
     * the earlier ones.
     *
     * @param services the planned services
     * @param workDirectory the temporary directory
     * @throws IOException in case a service could not be copied
     */
    private static void prepareCopies(List<Service> services, Path workDirectory) throws IOException {
        int index = 0;
        for (Service service : services) {
            if (service.steps.size() > 1) {
                index++;
                Path copy = workDirectory.resolve(Integer.toString(index)).resolve(service.name());
                copyTree(service.path, copy);
                service.copy = copy;
            }
        }
    }


    /**
     * Copies a directory tree without the build output, caches and the git directory.
     *
     * @param source the source directory
     * @param target the target directory
     * @throws IOException in case the tree could not be copied
     */
    static void copyTree(Path source, Path target) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                if (!directory.equals(source) && NOT_COPIED.contains(directory.getFileName().toString())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Files.createDirectories(target.resolve(source.relativize(directory).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.copy(file, target.resolve(source.relativize(file).toString()));
                return FileVisitResult.CONTINUE;
            }
        });
    }


    /**
     * Deletes a directory tree.
     *
     * @param directory the directory
     * @throws IOException in case the tree could not be deleted
     */
    private static void delete(Path directory) throws IOException {
        try (Stream<Path> walk = Files.walk(directory)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) {
                Files.delete(path);
            }
        }
    }


    /**
     * Starts a migration in a new Java process and collects its report.
     *
     * @param migration the migration source file
     * @param arguments the arguments
     * @return the exit code and the report
     * @throws IOException in case the process could not be started
     */
    private static Result migrate(Path migration, List<String> arguments) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(ProcessHandle.current().info().command().orElse("java"));
        // the output is read as UTF-8: a piped stdout uses the native encoding otherwise (e.g. cp1252 on Windows)
        command.add("-Dstdout.encoding=UTF-8");
        command.add(migration.toString());
        command.addAll(arguments);
        Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            return new Result(process.waitFor(), output);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(EXIT_FAILURE, output);
        }
    }


    /**
     * Finds the services of a directory: the directory itself or its direct sub directories.
     *
     * @param directory the directory
     * @return the service directories, sorted by name
     * @throws IOException in case the directory could not be read
     */
    static List<Path> discover(Path directory) throws IOException {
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

        // ISO-8859-1 reads every byte, the version itself is ASCII
        for (String line : Files.readAllLines(properties, StandardCharsets.ISO_8859_1)) {
            Matcher matcher = VERSION_LINE.matcher(line);
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        return null;
    }


    /**
     * Checks whether a service has uncommitted git changes. A directory which is no git repository counts as clean.
     *
     * @param service the service directory
     * @return true if the service directory has uncommitted changes
     */
    private static boolean isDirty(Path service) {
        try {
            Process process = new ProcessBuilder("git", "-C", service.toString(), "status", "--porcelain", "--", DOT).start();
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
     * Returns the newest line of a major version.
     *
     * @param major the major version
     * @param requested the requested version, for the error message
     * @return the newest line
     * @throws IllegalArgumentException in case there is no line of this major version
     */
    private String newestLineOfMajor(String major, String requested) {
        String newest = null;
        for (String line : lines) {
            if (line.startsWith(major + DOT)) {
                newest = line;
            }
        }

        if (newest == null) {
            throw new IllegalArgumentException("No migration to Quarkus " + requested + ".x available (available: " + String.join(", ", lines) + ").");
        }
        return newest;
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
     * The parsed command line options.
     */
    static final class Options {
        private final List<Path> directories = new ArrayList<>();
        private boolean apply;
        private boolean allowDirty;
        private Path reportFile;
        private String targetLine;
        private String exactTarget;
    }


    /**
     * A service and its planned migrations.
     */
    static final class Service {
        private final Path path;
        private final String version;
        private final List<String> steps = new ArrayList<>();
        private String status;
        private Path copy;

        /**
         * Constructor.
         *
         * @param path the service directory
         * @param version the Quarkus version
         */
        Service(Path path, String version) {
            this.path = path;
            this.version = version;
        }

        /**
         * Gets the service name.
         *
         * @return the name of the service directory
         */
        String name() {
            return path.toAbsolutePath().normalize().getFileName().toString();
        }

        /**
         * Gets the directory a migration works on: the temporary copy in a dry run of a chain, otherwise the service.
         *
         * @return the directory
         */
        Path workPath() {
            if (copy != null) {
                return copy;
            }
            return path;
        }
    }


    /**
     * The result of a migration process.
     *
     * @param exitCode the exit code
     * @param output the report
     */
    record Result(int exitCode, String output) {
    }
}
