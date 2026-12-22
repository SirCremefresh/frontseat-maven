package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;

/**
 * A release made by packaging again, at the release's versions ({@code mojoio.versions}, {@code mojoio.released}),
 * what a build tool built and kept at {@code 0.0.0}: each released project, in the order they depend on each
 * other, runs {@code -Dmojoio.only=<id> -Dmojoio.from=<cut>} with the mapping, over the state the build at
 * {@code 0.0.0} recorded. Nothing is compiled again. What is written from the cut on says the release's version;
 * what was written before it says {@code 0.0.0} unless its goal is named to run again ({@code mojoio.rerun}) or
 * the project binds it at the cut or later (the fixture's profile {@code late}). With either, what the slices
 * deploy is, byte for byte, what one ordinary build of the reactor with the same mapping deploys.
 */
class ReleasePackageIT {

    private static final String TEST = "release-package";
    private static final String GROUP = "com/example/release";
    private static final String OMIT = "-Dmojoio.omit=org.apache.maven.plugins:maven-surefire-plugin:test";
    /** lib and app are released at versions of their own; base is not, and was last released at 1.2.0. */
    private static final List<String> MAPPING = List.of("-Dmojoio.versions=lib=1.4.0,app=2.0.0",
            "-Dmojoio.released=base=1.2.0");
    private static final String FLATTEN = "org.codehaus.mojo:flatten-maven-plugin:flatten";
    /**
     * The goals bound before either cut that write the version, named to run again: flatten's POM, Spring Boot's
     * build-info.properties, the filtering of resources.
     */
    private static final String RERUN = "-Dmojoio.rerun=" + FLATTEN
            + ",org.springframework.boot:spring-boot-maven-plugin:build-info"
            + ",org.apache.maven.plugins:maven-resources-plugin:resources";
    /** What says the version is bound where a project is packed, or there once more. */
    private static final String LATE = "-Plate";

    private static boolean maven4() {
        return System.getProperty("mojoio.it.expectMavenVersion", "").startsWith("4");
    }

    /**
     * The POM flatten wrote, where it is deployed: Maven 3.9's POM of the project; Maven 4's build POM, beside the
     * consumer POM Maven 4 makes of the mapped model, which keeps the parent.
     */
    private static Path flattened(Path group, String artifact, String version) {
        return group.resolve(artifact).resolve(version).resolve(artifact + "-" + version + (maven4() ? "-build" : "") + ".pom");
    }

    /** A build of every project at {@code 0.0.0}, a project at a time, as a tool that ends each at {@code last}. */
    private static MavenBuild builtAtZero(String name, Path released, String last, String... flags) {
        MavenBuild build = MavenBuild.checkout(TEST, TEST, name);
        build = build.installingInto(build.emptyRepository(), released);
        for (String[] project : new String[][] {{".", "parent"}, {"base", "base"}, {"lib", "lib"}, {"app", "app"}}) {
            build.run(with(flags, last, "-pl", project[0], "-am", "-Dmojoio.only=" + project[1], OMIT));
        }
        return build;
    }

    /** base as it was last released, 1.2.0 (with the parent it then had, where it keeps one), in a repository. */
    private static Path earlierRelease(String name, String... flags) {
        MavenBuild earlier = MavenBuild.checkout(TEST, TEST, name + "-earlier");
        Path released = MavenBuild.emptyDir(TEST, name + "-released");
        earlier.installingInto(released).run(with(flags, "install", "-pl", "base", "-am",
                "-Dmojoio.versions=.=1.0.0,base=1.2.0"));
        return released;
    }

    /** The release of {@code projects}, each a slice from {@code cut} over what the build left, through {@code end}. */
    private static List<MavenBuild.Result> release(MavenBuild build, String cut, List<String> mapping,
                                                   List<String[]> projects, String[] end, String... flags) {
        List<MavenBuild.Result> results = new ArrayList<>();
        for (String[] project : projects) {
            List<String> args = new ArrayList<>(List.of(end));
            args.addAll(List.of("-pl", project[0], "-am", "-Dmojoio.only=" + project[1], "-Dmojoio.from=" + cut, OMIT));
            args.addAll(mapping);
            results.add(build.run(with(flags, args.toArray(String[]::new))));
        }
        return results;
    }

    private static final List<String[]> LIB_THEN_APP = List.of(new String[] {"lib", "lib"}, new String[] {"app", "app"});

    /** One ordinary build of the released projects with the mapping, deployed: what a release is held to. */
    private static MavenBuild reference(String name, Path released, Path staged, List<String> mapping, String projects,
                                        String... flags) {
        MavenBuild reference = MavenBuild.checkout(TEST, TEST, name + "-reference");
        reference = reference.installingInto(reference.emptyRepository(), released);
        List<String> args = new ArrayList<>(List.of("deploy", "-pl", projects, OMIT, deployTo(staged)));
        args.addAll(mapping);
        reference.run(with(flags, args.toArray(String[]::new)));
        return reference;
    }

    /**
     * The build at {@code 0.0.0} as a tool makes it (each project through {@code last}), released from {@code cut}
     * with what says the version named to run again or, given {@code flags}, as they bind it: no compiler execution
     * of the main classes runs, no class file of theirs is touched, and what is deployed is what the reference
     * deploys, byte for byte.
     */
    private static List<MavenBuild.Result> releasedAsOneBuildDeploys(String name, String last, String cut,
                                                                     String... flags) throws IOException {
        Path released = earlierRelease(name, flags);
        Path expected = MavenBuild.emptyDir(TEST, name + "-reference-staged");
        reference(name, released, expected, MAPPING, "lib,app", flags);
        assertSaysItsVersions(expected);

        MavenBuild build = builtAtZero(name, released, last, flags);
        // A test sees what it sees today: build-info and the filtered resource, at 0.0.0.
        assertTrue(Files.readString(build.dir().resolve("app/target/classes/META-INF/build-info.properties"))
                .contains("build.version=0.0.0"));
        assertEquals("app.version=0.0.0",
                Files.readString(build.dir().resolve("app/target/classes/app-version.properties")).trim());
        Map<String, String> classes = mainClasses(build.dir());
        assertEquals(3, classes.size(), classes.toString());

        Path staged = MavenBuild.emptyDir(TEST, name + "-staged");
        List<MavenBuild.Result> slices = release(build, cut, MAPPING, LIB_THEN_APP,
                new String[] {"deploy", deployTo(staged)}, flags.length == 0 ? new String[] {RERUN} : flags);

        for (MavenBuild.Result slice : slices) {
            assertFalse(ran(slice, "compile"), slice.log());
            assertTrue(slice.log().contains("[mojo-io] FROM  maven-compiler-plugin:compile@default-compile bound before "
                    + cut + ": replayed"), slice.log());
            // Before its test sources, a project's tests are compiled by the slice; where it is packed, nothing is.
            assertEquals(cut.equals("generate-test-sources"), ran(slice, "testCompile"), slice.log());
        }
        assertEquals(classes, mainClasses(build.dir()));
        assertSameFiles(expected, staged);
        return slices;
    }

    /**
     * The POMs as consumers have them (flatten at process-resources, build-info at its own phase, resources
     * filtered where they always are), released with the three goals named to run again: each runs in the slice of
     * the project it is bound in, of that project alone, although bound before the cut.
     */
    private static void releasedByRunningAgainWhatSaysTheVersion(String name, String last, String cut)
            throws IOException {
        List<MavenBuild.Result> slices = releasedAsOneBuildDeploys(name, last, cut);
        MavenBuild.Result lib = slices.get(0);
        MavenBuild.Result app = slices.get(1);
        for (MavenBuild.Result slice : slices) {
            assertTrue(slice.log().contains("[mojo-io] RERUN flatten-maven-plugin:flatten@flatten bound before " + cut
                    + ": run again (mojoio.rerun)"), slice.log());
            assertTrue(slice.log().contains("[mojo-io] RERUN maven-resources-plugin:resources@default-resources bound "
                    + "before " + cut + ": run again (mojoio.rerun)"), slice.log());
        }
        assertTrue(app.log().contains("[mojo-io] RERUN spring-boot-maven-plugin:build-info@build-info bound before " + cut
                + ": run again (mojoio.rerun)"), app.log());
        assertTrue(ran(lib, "flatten", "lib") && ran(lib, "resources", "lib"), lib.log());
        assertTrue(ran(app, "flatten", "app") && ran(app, "resources", "app") && ran(app, "build-info", "app"), app.log());
        // lib, which app's slice only reads, runs nothing in it.
        assertFalse(Pattern.compile("--- .* @ lib ---").matcher(app.log()).find(), app.log());
    }

    /** Forge builds each project through package, and releases it from where Frontseat's package starts. */
    @Test
    void aBuildThroughPackageIsReleasedFromItsTestSources() throws IOException {
        releasedByRunningAgainWhatSaysTheVersion("package-test-sources", "package", "generate-test-sources");
    }

    /** Forge builds each project through package, and releases it from where a project is packed. */
    @Test
    void aBuildThroughPackageIsReleasedFromWhereItIsPacked() throws IOException {
        releasedByRunningAgainWhatSaysTheVersion("package-prepare-package", "package", "prepare-package");
    }

    /** Frontseat compiles each project, and its package, from the test sources on, is the release. */
    @Test
    void aBuildThroughItsClassesIsReleasedFromItsTestSources() throws IOException {
        releasedByRunningAgainWhatSaysTheVersion("classes-test-sources", "process-classes", "generate-test-sources");
    }

    /** Frontseat compiles each project, and it is released from where a project is packed: no test is compiled. */
    @Test
    void aBuildThroughItsClassesIsReleasedFromWhereItIsPacked() throws IOException {
        releasedByRunningAgainWhatSaysTheVersion("classes-prepare-package", "process-classes", "prepare-package");
    }

    /**
     * A project that binds what says its version where it is packed (flatten there, build-info and the filtering
     * of resources there once more) is released with no goal named: all of it runs in the slice as it is.
     */
    @Test
    void whatIsBoundWhereAProjectIsPackedNeedsNoGoalRunAgain() throws IOException {
        for (MavenBuild.Result slice : releasedAsOneBuildDeploys("bound-late", "package", "prepare-package", LATE)) {
            assertFalse(slice.log().contains("[mojo-io] RERUN"), slice.log());
        }
    }

    /**
     * A release that ends where the projects are packed leaves, beside what the build at {@code 0.0.0} packed,
     * the files the reference has in the same places: each jar, its sources, and the POM flatten wrote.
     */
    @Test
    void aReleaseThatEndsPackagedLeavesTheFilesOfOneBuild() throws IOException {
        String name = "ends-packaged";
        Path released = earlierRelease(name);
        MavenBuild reference = reference(name, released, MavenBuild.emptyDir(TEST, name + "-reference-staged"), MAPPING,
                "lib,app");
        MavenBuild build = builtAtZero(name, released, "package");
        release(build, "prepare-package", MAPPING, LIB_THEN_APP, new String[] {"package"}, RERUN);
        List<String> files = List.of("lib/target/lib-1.4.0.jar", "lib/target/lib-1.4.0-sources.jar",
                "lib/.flattened-pom.xml", "app/target/app-2.0.0.jar", "app/target/app-2.0.0-sources.jar",
                "app/.flattened-pom.xml");
        for (String file : files) {
            assertArrayEquals(Files.readAllBytes(reference.dir().resolve(file)),
                    Files.readAllBytes(build.dir().resolve(file)), file);
        }
        // What the build at 0.0.0 packed is still there: a tool takes the release's files by their names.
        assertTrue(Files.isRegularFile(build.dir().resolve("app/target/app-0.0.0.jar")));

        // A goal run again recorded its state anew: the same slice with no goal named replays the POM flatten
        // wrote at the release's version, and packs the same jar.
        MavenBuild.Result replayed = release(build, "prepare-package", MAPPING, LIB_THEN_APP.subList(0, 1),
                new String[] {"package"}).get(0);
        assertTrue(replayed.log().contains("[mojo-io] FROM  flatten-maven-plugin:flatten@flatten bound before "
                + "prepare-package: replayed"), replayed.log());
        assertFalse(ran(replayed, "flatten", "lib"), replayed.log());
        assertArrayEquals(Files.readAllBytes(reference.dir().resolve(files.get(0))),
                Files.readAllBytes(build.dir().resolve(files.get(0))));
    }

    /**
     * The released projects in one Maven, app named before lib in {@code -pl} and in {@code mojoio.only}: Maven runs
     * them in the order they depend on each other, so app nests the lib this build released and not the one the
     * build at {@code 0.0.0} left. One at a time and in parallel, what is deployed is what the reference deploys.
     */
    @Test
    void theReleasedProjectsAreReleasedInOneMavenInWhateverOrderTheyAreNamed() throws IOException {
        String name = "one-maven";
        Path released = earlierRelease(name);
        Path expected = MavenBuild.emptyDir(TEST, name + "-reference-staged");
        reference(name, released, expected, MAPPING, "lib,app");
        for (String threads : List.of("-T1", "-T4")) {
            MavenBuild build = builtAtZero(name + threads, released, "package");
            Map<String, String> classes = mainClasses(build.dir());
            Path staged = MavenBuild.emptyDir(TEST, name + threads + "-staged");
            MavenBuild.Result slice = release(build, "prepare-package", MAPPING,
                    List.<String[]>of(new String[] {"app,lib", "app,lib"}), new String[] {"deploy", deployTo(staged)},
                    RERUN, threads).get(0);
            assertTrue(ran(slice, "deploy", "lib") && ran(slice, "deploy", "app"), slice.log());
            assertFalse(ran(slice, "compile") || ran(slice, "testCompile"), slice.log());
            // base, which is not released, runs nothing.
            assertFalse(Pattern.compile("--- .* @ base ---").matcher(slice.log()).find(), slice.log());
            assertEquals(classes, mainClasses(build.dir()));
            assertSameFiles(expected, staged);
        }
    }

    /**
     * A parent the published POMs keep (flatten resolves only the CI-friendly version) is a project of the map
     * like any other: released at a version of its own, from the same cut, and named at it by lib's and app's POMs.
     */
    @Test
    void aParentThePublishedPomsKeepIsReleasedAtItsVersion() throws IOException {
        String name = "kept-parent";
        String kept = "-Dflatten.mode=resolveCiFriendliesOnly";
        List<String> mapping = List.of("-Dmojoio.versions=.=3.0.0,lib=1.4.0,app=2.0.0", "-Dmojoio.released=base=1.2.0");
        Path released = earlierRelease(name, kept);
        Path expected = MavenBuild.emptyDir(TEST, name + "-reference-staged");
        // All but base: named with its modules' parent, Maven 4 would select base with it.
        reference(name, released, expected, mapping, "!base", kept);
        String app = Files.readString(expected.resolve(GROUP).resolve("app/2.0.0/app-2.0.0.pom"));
        assertTrue(Pattern.compile("<parent>.*<artifactId>parent</artifactId>\\s*<version>3\\.0\\.0</version>.*</parent>"
                + ".*<artifactId>app</artifactId>\\s*<version>2\\.0\\.0</version>", Pattern.DOTALL).matcher(app).find(), app);

        MavenBuild build = builtAtZero(name, released, "package", kept);
        Path staged = MavenBuild.emptyDir(TEST, name + "-staged");
        release(build, "prepare-package", mapping, List.of(new String[] {".", "parent"}, new String[] {"lib", "lib"},
                new String[] {"app", "app"}), new String[] {"deploy", deployTo(staged)}, RERUN, kept);
        assertTrue(Files.isRegularFile(staged.resolve(GROUP).resolve("parent/3.0.0/parent-3.0.0.pom")));
        assertSameFiles(expected, staged);
    }

    /**
     * With flatten alone named to run again, what else was written before the cut says the version it was built
     * at: Spring Boot's build-info.properties and a filtered resource, in the project's own jar and in the jar of
     * it another nests. What flatten writes, and what is written as a project is packed, says the release's: the
     * POM published and the POM in the jar, the files' names, the manifest, pom.properties, the names of nested
     * jars.
     */
    @Test
    void whatIsWrittenBeforeTheCutAndNotRunAgainSaysTheVersionItWasBuiltAt() throws IOException {
        String name = "early";
        Path released = earlierRelease(name);
        MavenBuild build = builtAtZero(name, released, "package");
        Path staged = MavenBuild.emptyDir(TEST, name + "-staged");
        for (MavenBuild.Result slice : release(build, "generate-test-sources", MAPPING, LIB_THEN_APP,
                new String[] {"deploy", deployTo(staged)}, "-Dmojoio.rerun=" + FLATTEN)) {
            assertFalse(ran(slice, "build-info") || ran(slice, "resources"), slice.log());
        }

        Path group = staged.resolve(GROUP);
        Path app = group.resolve("app/2.0.0/app-2.0.0.jar");
        Path lib = group.resolve("lib/1.4.0/lib-1.4.0.jar");
        assertTrue(Files.isRegularFile(group.resolve("app/2.0.0/app-2.0.0-sources.jar")));
        assertTrue(Files.isRegularFile(group.resolve("lib/1.4.0/lib-1.4.0-sources.jar")));
        // As it is packed: the release's versions.
        assertNames(Files.readString(flattened(group, "app", "2.0.0")), "app", "2.0.0", "lib", "1.4.0");
        assertNames(Files.readString(flattened(group, "lib", "1.4.0")), "lib", "1.4.0", "base", "1.2.0");
        assertNames(entry(app, "META-INF/maven/com.example.release/app/pom.xml"), "app", "2.0.0", "lib", "1.4.0");
        assertTrue(entry(app, "META-INF/maven/com.example.release/app/pom.properties").contains("version=2.0.0"));
        assertTrue(entry(app, "META-INF/MANIFEST.MF").contains("Implementation-Version: 2.0.0"));
        assertTrue(entry(lib, "META-INF/MANIFEST.MF").contains("Implementation-Version: 1.4.0"));
        byte[] nestedLib = bytes(app, "BOOT-INF/lib/lib-1.4.0.jar");
        assertTrue(entry(nestedLib, "META-INF/maven/com.example.release/lib/pom.properties").contains("version=1.4.0"));
        assertTrue(entry(bytes(app, "BOOT-INF/lib/base-1.2.0.jar"), "META-INF/maven/com.example.release/base/pom.properties")
                .contains("version=1.2.0"));
        // Before the cut: the version of the build that wrote it.
        assertTrue(entry(app, "META-INF/build-info.properties").contains("build.version=0.0.0"));
        assertEquals("app.version=0.0.0", entry(app, "BOOT-INF/classes/app-version.properties").trim());
        assertEquals("lib.version=0.0.0", entry(lib, "lib-version.properties").trim());
        assertEquals("lib.version=0.0.0", entry(nestedLib, "lib-version.properties").trim());
    }

    /**
     * flatten bound before the cut and not named to run again: the POM it wrote at {@code 0.0.0} is the project's
     * again once its state is replayed, and would be deployed as the POM of the release. The slice is refused by
     * name, which says the goal to run again, before anything of the project runs, and nothing is deployed.
     */
    @Test
    void aPomWrittenBeforeTheCutAtAnotherVersionIsRefused() throws IOException {
        String name = "early-pom";
        Path released = earlierRelease(name);
        MavenBuild build = builtAtZero(name, released, "package");
        Path staged = MavenBuild.emptyDir(TEST, name + "-staged");
        List<String> args = new ArrayList<>(List.of("deploy", deployTo(staged), "-pl", "lib", "-am", "-Dmojoio.only=lib",
                "-Dmojoio.from=generate-test-sources", OMIT));
        args.addAll(MAPPING);
        MavenBuild.Result refused = build.runAllowingFailure(args.toArray(String[]::new));
        assertFalse(refused.exitCode() == 0, refused.log());
        assertTrue(refused.log().contains("[mojo-io] REFUSED version-mapping: the POM "
                + "org.codehaus.mojo:flatten-maven-plugin:flatten@flatten set for com.example.release:lib, "
                + ".flattened-pom.xml, says version 0.0.0, and the project is at 1.4.0"), refused.log());
        assertTrue(refused.log().contains("Run the goal again in this build (-Dmojoio.rerun=" + FLATTEN + "), or bind "
                + "it at generate-test-sources or later, so that it writes the POM in this build."), refused.log());
        assertFalse(ran(refused, "jar"), refused.log());
        assertFalse(Files.exists(staged));
        // The same build, with no mapping, replays the POM as it did: it is the POM of that version.
        build.run("package", "-pl", "lib", "-am", "-Dmojoio.only=lib", "-Dmojoio.from=generate-test-sources", OMIT);
    }

    /**
     * A goal bound before the cut whose change of the project no state can hold (build-helper's add-resource) would
     * be missing from the release without a word: the release is refused by name, and passes with the goal named to
     * run again. The control: with no mapping, the same run warns and passes.
     */
    @Test
    void aGoalWhoseStateCannotBeReplayedIsRefusedInARelease() {
        MavenBuild build = MavenBuild.checkout("basic-multimodule", TEST, "unreplayable");
        String goal = "org.codehaus.mojo:build-helper-maven-plugin:add-resource";
        String[] lib = {"package", "-Pmore-resources", "-pl", "lib-core", "-am", "-Dmojoio.only=lib-core", OMIT};
        build.run(lib);

        String cut = "-Dmojoio.from=prepare-package";
        String versions = "-Dmojoio.versions=.=2.0.0";
        MavenBuild.Result refused = build.runAllowingFailure(with(lib, cut, versions));
        assertFalse(refused.exitCode() == 0, refused.log());
        assertTrue(refused.log().contains("[mojo-io] REFUSED version-mapping: what " + goal + "@more-resources did to "
                + "com.example.samples:lib-core cannot be replayed (execution changed project resources)"), refused.log());
        assertTrue(refused.log().contains("-Dmojoio.rerun=" + goal), refused.log());
        assertFalse(ran(refused, "jar"), refused.log());

        MavenBuild.Result released = build.run(with(lib, cut, versions, "-Dmojoio.rerun=" + goal));
        assertTrue(ran(released, "add-resource"), released.log());
        assertTrue(Files.isRegularFile(build.dir().resolve("lib-core/target/lib-core-2.0.0.jar")), released.log());

        MavenBuild.Result unmapped = build.run(with(lib, cut));
        assertTrue(unmapped.log().contains("[mojo-io] cannot replay "), unmapped.log());
    }

    /**
     * A fetch for a build that ends in {@code deploy}, as a release's slices do ({@code mojoio.resolve=deploy}),
     * resolves the plugins bound after {@code verify}, Maven's install and deploy among them. The control: a fetch
     * for a build resolves neither.
     */
    @Test
    void aFetchForAReleaseResolvesThePluginsBoundAfterVerify() {
        MavenBuild build = MavenBuild.checkout(TEST, TEST, "fetch");
        for (String resolve : List.of("build", "deploy")) {
            JsonNode model = ModelFile.describe(build, "-Dmojoio.resolve=" + resolve,
                    "-Dmaven.repo.local=" + build.emptyRepository(), "-pl", "lib", "-am", "validate");
            boolean deploy = false;
            boolean install = false;
            JsonNode lib = ModelFile.project(model, "com.example.release:lib");
            for (JsonNode r : lib.get("resolved")) {
                deploy |= r.get("coordinate").asText().startsWith("org.apache.maven.plugins:maven-deploy-plugin:");
                install |= r.get("coordinate").asText().startsWith("org.apache.maven.plugins:maven-install-plugin:");
            }
            assertEquals(resolve.equals("deploy"), deploy, resolve + ": " + lib.get("resolved"));
            assertEquals(resolve.equals("deploy"), install, resolve + ": " + lib.get("resolved"));
        }
    }

    /** What the reference deploys says the release's versions wherever a version is said. */
    private static void assertSaysItsVersions(Path staged) throws IOException {
        Path group = staged.resolve(GROUP);
        Path app = group.resolve("app/2.0.0/app-2.0.0.jar");
        Path lib = group.resolve("lib/1.4.0/lib-1.4.0.jar");
        String appPom = Files.readString(flattened(group, "app", "2.0.0"));
        assertNames(appPom, "app", "2.0.0", "lib", "1.4.0");
        assertFalse(appPom.contains("<parent>"), appPom);
        assertNames(Files.readString(flattened(group, "lib", "1.4.0")), "lib", "1.4.0", "base", "1.2.0");
        if (maven4()) {
            // Maven 4's consumer POM names the release's versions too, and keeps the parent the mapping leaves.
            String consumer = Files.readString(group.resolve("app/2.0.0/app-2.0.0.pom"));
            assertTrue(Pattern.compile("<artifactId>app</artifactId>\\s*<version>2\\.0\\.0</version>").matcher(consumer).find(), consumer);
            assertTrue(Pattern.compile("<artifactId>lib</artifactId>\\s*<version>1\\.4\\.0</version>").matcher(consumer).find(), consumer);
        }
        assertNames(entry(app, "META-INF/maven/com.example.release/app/pom.xml"), "app", "2.0.0", "lib", "1.4.0");
        assertTrue(entry(app, "META-INF/maven/com.example.release/app/pom.properties").contains("version=2.0.0"));
        assertTrue(entry(app, "META-INF/MANIFEST.MF").contains("Implementation-Version: 2.0.0"));
        assertTrue(entry(app, "META-INF/build-info.properties").contains("build.version=2.0.0"));
        assertEquals("app.version=2.0.0", entry(app, "BOOT-INF/classes/app-version.properties").trim());
        byte[] nestedLib = bytes(app, "BOOT-INF/lib/lib-1.4.0.jar");
        assertArrayEquals(Files.readAllBytes(lib), nestedLib);
        assertTrue(entry(nestedLib, "META-INF/maven/com.example.release/lib/pom.properties").contains("version=1.4.0"));
        assertEquals("lib.version=1.4.0", entry(nestedLib, "lib-version.properties").trim());
        assertTrue(entry(bytes(app, "BOOT-INF/lib/base-1.2.0.jar"), "META-INF/maven/com.example.release/base/pom.properties")
                .contains("version=1.2.0"));
        try (ZipFile sources = new ZipFile(group.resolve("app/2.0.0/app-2.0.0-sources.jar").toFile())) {
            assertTrue(sources.getEntry("sample/release/app/App.java") != null);
        }
    }

    /** A POM that says {@code artifact} at {@code version} and depends on {@code on} at {@code onVersion}. */
    private static void assertNames(String pom, String artifact, String version, String on, String onVersion) {
        assertTrue(Pattern.compile("<artifactId>" + artifact + "</artifactId>\\s*<version>" + Pattern.quote(version)
                + "</version>").matcher(pom).find(), pom);
        assertTrue(Pattern.compile("<artifactId>" + on + "</artifactId>\\s*<version>" + Pattern.quote(onVersion)
                + "</version>").matcher(pom).find(), pom);
        assertFalse(pom.contains("0.0.0"), pom);
    }

    /** Every jar and POM {@code expected} holds is in {@code actual}, with the same bytes, and no other is. */
    private static void assertSameFiles(Path expected, Path actual) throws IOException {
        Map<String, String> want = artifacts(expected);
        assertFalse(want.isEmpty());
        assertEquals(want, artifacts(actual));
    }

    /** The jars and POMs beneath {@code repository}, by path, each with the hash of its bytes. */
    private static Map<String, String> artifacts(Path repository) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> files = Files.walk(repository)) {
            for (Path file : files.filter(Files::isRegularFile)
                    .filter(f -> f.toString().endsWith(".jar") || f.toString().endsWith(".pom")).toList()) {
                out.put(repository.relativize(file).toString(), sha256(Files.readAllBytes(file)));
            }
        }
        return out;
    }

    /** Each class file of the projects' main classes, with the hash of its bytes and when it was last written. */
    private static Map<String, String> mainClasses(Path checkout) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> files = Files.walk(checkout)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".class"))
                    .filter(f -> checkout.relativize(f).toString().contains("target/classes/")).toList()) {
                out.put(checkout.relativize(file).toString(), sha256(Files.readAllBytes(file)) + " @ "
                        + Files.getLastModifiedTime(file).toMillis());
            }
        }
        return out;
    }

    /** A mojo Maven ran, by the banner it logs as it starts one: {@code --- compiler:3.13.0:compile (…) @ lib ---}. */
    private static boolean ran(MavenBuild.Result result, String goal) {
        return Pattern.compile("--- [\\w.-]+:[\\w.-]+:" + Pattern.quote(goal) + " \\([^)]*\\) @ ").matcher(result.log()).find();
    }

    /** As above, in the project {@code project}. */
    private static boolean ran(MavenBuild.Result result, String goal, String project) {
        return Pattern.compile("--- [\\w.-]+:[\\w.-]+:" + Pattern.quote(goal) + " \\([^)]*\\) @ " + project + " ---")
                .matcher(result.log()).find();
    }

    private static String deployTo(Path repository) {
        return "-DaltDeploymentRepository=local::" + repository.toUri();
    }

    private static String[] with(String[] flags, String... more) {
        List<String> all = new ArrayList<>(List.of(more));
        all.addAll(List.of(flags));
        return all.toArray(String[]::new);
    }

    private static String entry(Path jar, String name) throws IOException {
        return new String(bytes(jar, name), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(Path jar, String name) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry(name);
            assertTrue(entry != null, name + " in " + jar);
            return zip.getInputStream(entry).readAllBytes();
        }
    }

    /** An entry of a jar held in memory: one nested in another. */
    private static String entry(byte[] jar, String name) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(jar))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (entry.getName().equals(name)) {
                    return new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError(name + " in a nested jar");
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new UncheckedIOException(new IOException(e));
        }
    }
}
