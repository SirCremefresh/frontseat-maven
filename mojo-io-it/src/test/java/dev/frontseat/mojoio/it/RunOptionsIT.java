package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import org.junit.jupiter.api.Test;

/**
 * How a tool runs one stage of one project: from a phase ({@code mojoio.from}), what is bound before it
 * replayed, but for the goals named to run again ({@code mojoio.rerun}); leaving goals out
 * ({@code mojoio.omit}), as a build that runs no test does; and told where it
 * expects the main artifact ({@code mojoio.artifact.expect}), said by name where Maven made it elsewhere.
 */
class RunOptionsIT {

    private static final String PROJECT = "basic-multimodule";
    private static final String LIB = "com.example.samples:lib-core";

    /**
     * Built from generate-test-sources through verify, the compile is replayed and not run again, and the
     * tests omitted do not run; the jar is made. The control: the same run, nothing omitted, runs them.
     */
    @Test
    void aRunFromAPhaseReplaysWhatIsBeforeItAndLeavesOutWhatItOmits() {
        MavenBuild build = MavenBuild.checkout(PROJECT, "run-options", "from");
        build.run("-pl", LIB, "-am", "-Dmojoio.only=" + LIB, "process-classes");
        MavenBuild.Result omitted = build.run("-pl", LIB, "-am", "-Dmojoio.only=" + LIB,
                "-Dmojoio.from=generate-test-sources",
                "-Dmojoio.omit=org.apache.maven.plugins:maven-surefire-plugin:test", "verify");
        assertTrue(omitted.log().contains("[mojo-io] FROM  maven-compiler-plugin:compile@default-compile bound before "
                + "generate-test-sources: replayed"), omitted.log());
        assertFalse(omitted.log().contains("maven-compiler-plugin:3.13.0:compile (default-compile)"), omitted.log());
        assertTrue(omitted.log().contains("[mojo-io] OMIT  maven-surefire-plugin:test@default-test"), omitted.log());
        assertFalse(Files.exists(build.dir().resolve("lib-core/target/surefire-reports")), omitted.log());
        assertTrue(Files.isRegularFile(build.dir().resolve("lib-core/target/test-classes/sample/core/GreeterTest.class")));
        assertTrue(Files.isRegularFile(build.dir().resolve("lib-core/target/lib-core-1.0.0-SNAPSHOT.jar")));

        MavenBuild.Result all = build.run("-pl", LIB, "-am", "-Dmojoio.only=" + LIB,
                "-Dmojoio.from=generate-test-sources", "verify");
        assertTrue(Files.isDirectory(build.dir().resolve("lib-core/target/surefire-reports")), all.log());
    }

    /**
     * A goal named to run again runs although it is bound before the phase the run starts from, and what else is
     * bound before that phase is replayed. Naming a goal bound at that phase or later, or naming one in a run that
     * starts from no phase, changes nothing: it runs once, as it would. A goal both named and omitted is omitted.
     */
    @Test
    void aGoalNamedToRunAgainRunsAlthoughBoundBeforeThePhase() {
        String resources = "org.apache.maven.plugins:maven-resources-plugin:resources";
        String jar = "org.apache.maven.plugins:maven-jar-plugin:jar";
        String noTests = "-Dmojoio.omit=org.apache.maven.plugins:maven-surefire-plugin:test";
        String rerun = "[mojo-io] RERUN maven-resources-plugin:resources@default-resources bound before "
                + "generate-test-sources: run again (mojoio.rerun)";
        String replayed = "[mojo-io] FROM  maven-resources-plugin:resources@default-resources bound before "
                + "generate-test-sources: replayed";
        MavenBuild build = MavenBuild.checkout(PROJECT, "run-options", "rerun");
        build.run("-pl", LIB, "-am", "-Dmojoio.only=" + LIB, "process-classes");

        MavenBuild.Result again = build.run("-pl", LIB, "-am", "-Dmojoio.only=" + LIB,
                "-Dmojoio.from=generate-test-sources", noTests, "-Dmojoio.rerun=" + resources + "," + jar, "package");
        assertTrue(again.log().contains(rerun), again.log());
        assertEquals(1, runs(again, "resources (default-resources) @ lib-core"), again.log());
        assertTrue(again.log().contains("[mojo-io] FROM  maven-compiler-plugin:compile@default-compile bound before "
                + "generate-test-sources: replayed"), again.log());
        assertEquals(0, runs(again, "compile (default-compile) @ lib-core"), again.log());
        // Bound at package, after the phase: run once, as it is with no goal named.
        assertFalse(again.log().contains("[mojo-io] RERUN maven-jar-plugin"), again.log());
        assertEquals(1, runs(again, "jar (default-jar) @ lib-core"), again.log());
        // The parent, which the run only reads, runs nothing.
        assertFalse(again.log().contains("@ basic-multimodule ---"), again.log());

        MavenBuild.Result control = build.run("-pl", LIB, "-am", "-Dmojoio.only=" + LIB,
                "-Dmojoio.from=generate-test-sources", noTests, "package");
        assertTrue(control.log().contains(replayed), control.log());
        assertEquals(0, runs(control, "resources (default-resources) @ lib-core"), control.log());

        MavenBuild.Result omitted = build.run("-pl", LIB, "-am", "-Dmojoio.only=" + LIB,
                "-Dmojoio.from=generate-test-sources", noTests + "," + resources, "-Dmojoio.rerun=" + resources, "package");
        assertTrue(omitted.log().contains("[mojo-io] OMIT  maven-resources-plugin:resources@default-resources"),
                omitted.log());
        assertEquals(0, runs(omitted, "resources (default-resources) @ lib-core"), omitted.log());

        MavenBuild.Result whole = build.run("-pl", LIB, "-am", "-Dmojoio.only=" + LIB, "-Dmojoio.rerun=" + resources,
                "process-classes");
        assertFalse(whole.log().contains("[mojo-io] RERUN"), whole.log());
        assertEquals(1, runs(whole, "resources (default-resources) @ lib-core"), whole.log());
    }

    /** How many executions whose banner ends with {@code banner} Maven ran: {@code --- …:goal (id) @ project ---}. */
    private static int runs(MavenBuild.Result result, String banner) {
        return (int) result.log().lines().filter(l -> l.contains("--- ") && l.contains(":" + banner + " ---")).count();
    }

    /**
     * A main artifact Maven made elsewhere than the tool expected is said by name, and the build passes.
     * The control: expected where Maven makes it, nothing is said.
     */
    @Test
    void aMainArtifactMadeElsewhereThanExpectedIsSaidByName() {
        MavenBuild build = MavenBuild.checkout(PROJECT, "run-options", "expect");
        MavenBuild.Result elsewhere = build.run("-pl", LIB, "-am", "-Dmojoio.only=" + LIB, "-DskipTests",
                "-Dmojoio.artifact.expect=lib-core/target/elsewhere.jar", "package");
        assertTrue(elsewhere.log().contains("[mojo-io] ARTIFACT " + LIB + " was expected at "
                + build.dir().resolve("lib-core/target/elsewhere.jar") + ", and Maven made "
                + build.dir().resolve("lib-core/target/lib-core-1.0.0-SNAPSHOT.jar")), elsewhere.log());

        MavenBuild.Result there = build.run("-pl", LIB, "-am", "-Dmojoio.only=" + LIB, "-DskipTests",
                "-Dmojoio.artifact.expect=lib-core/target/lib-core-1.0.0-SNAPSHOT.jar", "package");
        assertFalse(there.log().contains("[mojo-io] ARTIFACT"), there.log());
    }
}
