package eu.wohlben.qits.workspacedaemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** qits-3148: the push rule a push gets, when it gets none, and where real git then pushes. */
class PushBaseTest {

  private static final String CLONE = "https://githost.qits.example.test/git";
  private static final String PUSH = "https://githost-go.qits.example.test/git";
  private static final String RULE = "url." + PUSH + "/.pushInsteadOf";

  @Test
  void aDifferentPushBaseIsAPushInsteadOfRuleNeverAPushUrl() {
    PushBase base = PushBase.of(CLONE + "/", PUSH + "/");

    assertEquals(List.of("-c", RULE + "=" + CLONE + "/"), base.options());
  }

  @Test
  void withoutADifferentPushBaseEveryPushIsAsBefore() {
    assertEquals(List.of(), PushBase.NONE.options());
    assertEquals(List.of(), PushBase.of(CLONE, null).options());
    assertEquals(List.of(), PushBase.of(CLONE, "  ").options());
    assertEquals(List.of(), PushBase.of(CLONE, CLONE + "/").options());
    assertEquals(List.of(), PushBase.of("", PUSH).options());
    Map<String, String> env = Map.of("A", "b");
    assertSame(env, PushBase.of(CLONE, CLONE).environment(env, name -> null));
  }

  @Test
  void theHarnessEnvironmentGetsTheRuleAsTheFirstPair() {
    Map<String, String> env = PushBase.of(CLONE, PUSH).environment(Map.of("A", "b"), name -> null);

    assertEquals("1", env.get("GIT_CONFIG_COUNT"));
    assertEquals(RULE, env.get("GIT_CONFIG_KEY_0"));
    assertEquals(CLONE + "/", env.get("GIT_CONFIG_VALUE_0"));
    assertEquals("b", env.get("A"));
  }

  @Test
  void theRuleIsAppendedAfterPairsAlreadyThere() {
    Map<String, String> own =
        Map.of("GIT_CONFIG_COUNT", "2", "GIT_CONFIG_KEY_0", "a.b", "GIT_CONFIG_KEY_1", "c.d");
    Map<String, String> env = PushBase.of(CLONE, PUSH).environment(own, name -> null);
    assertEquals("3", env.get("GIT_CONFIG_COUNT"));
    assertEquals(RULE, env.get("GIT_CONFIG_KEY_2"));
    assertEquals("a.b", env.get("GIT_CONFIG_KEY_0"));

    // The count only the process carries: its pairs stay, the rule goes after them.
    Map<String, String> inherited =
        PushBase.of(CLONE, PUSH)
            .environment(Map.of(), name -> name.equals("GIT_CONFIG_COUNT") ? "1" : null);
    assertEquals("2", inherited.get("GIT_CONFIG_COUNT"));
    assertEquals(RULE, inherited.get("GIT_CONFIG_KEY_1"));

    Map<String, String> broken = Map.of("GIT_CONFIG_COUNT", "x");
    assertSame(broken, PushBase.of(CLONE, PUSH).environment(broken, name -> null));
  }

  // --- real git ------------------------------------------------------------------------------------

  /** A clone of {@code clone/repo.git} with one new branch; the push base holds a copy. */
  private record Setup(Path work, Path cloneBase, Path push, Path elsewhere, Path global) {}

  private static Setup setup(Path tmp) throws Exception {
    Path clone = Files.createDirectories(tmp.resolve("clone"));
    Path push = Files.createDirectories(tmp.resolve("push"));
    Path elsewhere = Files.createDirectories(tmp.resolve("elsewhere"));
    Path seed = Files.createDirectories(tmp.resolve("seed"));
    git(seed, Map.of(), "init", "--quiet", "-b", "main");
    git(seed, Map.of(), "commit", "--quiet", "--allow-empty", "-m", "first");
    for (Path base : List.of(clone, push, elsewhere)) {
      git(tmp, Map.of(), "clone", "--quiet", "--bare", seed.toString(), base.resolve("repo.git").toString());
    }
    Path work = tmp.resolve("work");
    git(tmp, Map.of(), "clone", "--quiet", clone.resolve("repo.git").toString(), work.toString());
    git(work, Map.of(), "switch", "--quiet", "-c", "ticket/qits-1");
    git(work, Map.of(), "commit", "--quiet", "--allow-empty", "-m", "fix");
    Path global = tmp.resolve("gitconfig");
    Files.writeString(global, "");
    return new Setup(work, clone, push, elsewhere, global);
  }

  private static boolean has(Path base, String branch) throws Exception {
    return !git(base.resolve("repo.git"), Map.of(), "branch", "--list", branch).isBlank();
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  void theDaemonsPushGoesToThePushBaseEvenWhenAGlobalInsteadOfMapsItElsewhere(@TempDir Path tmp)
      throws Exception {
    Setup s = setup(tmp);
    // Like the node mirror's routing file: the clone base read from a mirror, and an insteadOf
    // that would carry a push to the push base off somewhere else, were it a pushurl.
    Files.writeString(
        s.global(),
        "[url \"" + s.elsewhere() + "/\"]\n\tinsteadOf = " + s.push() + "/\n"
            + "[url \"" + s.elsewhere() + "/\"]\n\tinsteadOf = " + s.cloneBase() + "/\n");
    PushBase base = PushBase.of(s.cloneBase().toString(), s.push().toString());
    Map<String, String> env = Map.of("GIT_CONFIG_GLOBAL", s.global().toString());

    List<String> argv = new ArrayList<>(base.options());
    argv.addAll(List.of("push", "--quiet", "origin", "ticket/qits-1"));
    git(s.work(), env, argv.toArray(String[]::new));

    assertTrue(has(s.push(), "ticket/qits-1"), "pushed to the push base");
    assertTrue(!has(s.elsewhere(), "ticket/qits-1"), "not where insteadOf points");
    assertTrue(!has(s.cloneBase(), "ticket/qits-1"), "not to the clone base");
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  void anAgentsOwnPushFollowsTheRuleInItsEnvironment(@TempDir Path tmp) throws Exception {
    Setup s = setup(tmp);
    Files.writeString(
        s.global(), "[url \"" + s.elsewhere() + "/\"]\n\tinsteadOf = " + s.push() + "/\n");
    Map<String, String> env = new HashMap<>();
    env.put("GIT_CONFIG_GLOBAL", s.global().toString());
    env.put("GIT_CONFIG_COUNT", "1");
    env.put("GIT_CONFIG_KEY_0", "push.default");
    env.put("GIT_CONFIG_VALUE_0", "current");
    env = PushBase.of(s.cloneBase().toString(), s.push().toString()).environment(env, name -> null);

    // A plain `git push`, as an agent types it: push.default from the pair already there.
    git(s.work(), env, "push", "--quiet", "origin");

    assertTrue(has(s.push(), "ticket/qits-1"), "pushed to the push base");
    assertTrue(!has(s.elsewhere(), "ticket/qits-1"));
    assertTrue(!has(s.cloneBase(), "ticket/qits-1"));
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  void onAMirroredNodeTheRoutingFilesOwnPushRuleWinsTheTie(@TempDir Path tmp) throws Exception {
    Setup s = setup(tmp);
    // The routing file names its own push target for the clone base, read before -c.
    Files.writeString(
        s.global(), "[url \"" + s.elsewhere() + "/\"]\n\tpushInsteadOf = " + s.cloneBase() + "/\n");
    PushBase base = PushBase.of(s.cloneBase().toString(), s.push().toString());

    List<String> argv = new ArrayList<>(base.options());
    argv.addAll(List.of("push", "--quiet", "origin", "ticket/qits-1"));
    git(s.work(), Map.of("GIT_CONFIG_GLOBAL", s.global().toString()), argv.toArray(String[]::new));

    assertTrue(has(s.elsewhere(), "ticket/qits-1"), "the routing file's rule");
    assertTrue(!has(s.push(), "ticket/qits-1"));
  }

  /** git in {@code dir} with {@code env}, no system config, and a fixed identity. */
  private static String git(Path dir, Map<String, String> env, String... args)
      throws IOException, InterruptedException {
    List<String> argv = new ArrayList<>(List.of("git"));
    argv.addAll(List.of(args));
    ProcessBuilder builder = new ProcessBuilder(argv).directory(dir.toFile());
    Map<String, String> e = builder.environment();
    e.keySet().removeIf(k -> k.startsWith("GIT_"));
    e.put("GIT_CONFIG_NOSYSTEM", "1");
    e.put("GIT_CONFIG_GLOBAL", "/dev/null");
    e.put("GIT_TERMINAL_PROMPT", "0");
    e.put("GIT_AUTHOR_NAME", "t");
    e.put("GIT_AUTHOR_EMAIL", "t@t");
    e.put("GIT_COMMITTER_NAME", "t");
    e.put("GIT_COMMITTER_EMAIL", "t@t");
    e.putAll(env);
    Process process = builder.redirectErrorStream(true).start();
    String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    if (process.waitFor() != 0) {
      throw new IllegalStateException("git " + args[0] + " failed: " + out);
    }
    return out;
  }
}
