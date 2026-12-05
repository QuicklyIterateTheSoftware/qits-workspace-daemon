package eu.wohlben.qits.workspacedaemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.workspacedaemon.Provisioner.Env;
import eu.wohlben.qits.workspacedaemon.protocol.CommandChunk;
import eu.wohlben.qits.workspacedaemon.protocol.DaemonLog;
import eu.wohlben.qits.workspacedaemon.protocol.DaemonMessage;
import eu.wohlben.qits.workspacedaemon.protocol.ProvisionFailed;
import eu.wohlben.qits.workspacedaemon.protocol.Provisioned;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Container-free coverage of the {@link Provisioner}'s pure decision helpers — the git base,
 * project-scoped vs. id addressing, {@code .gitmodules} parsing, and basename normalization. The
 * end-to-end clone + submodule walk against a live qits-githost is the extended real-docker IT's
 * job; here we pin the logic that decides <em>what</em> the daemon clones and how it addresses
 * submodule redirects, mirroring {@link WorkspaceDescriberTest}'s parse-only approach.
 *
 * <p>The base-clone cases below do drive real {@code git} against local origins, because what they
 * prove <em>is</em> the clone. They never touch {@code /workspace}: every command the {@link
 * Provisioner} forks addresses its checkout absolutely, so a stated base directory is enough.
 */
class ProvisionerTest {

  private static final String GIT_BASE = "http://qits-githost:8080/git";

  private static Env env(String projectId, String repoName) {
    return env(projectId, repoName, "");
  }

  private static Env env(String projectId, String repoName, String gitBaseUrl) {
    return new Env("ws-1", "repo-abc", projectId, repoName, gitBaseUrl);
  }

  /** Collects the messages a decision emits, so a silent refusal fails the test. */
  private static List<DaemonMessage> emitted(Env env) {
    List<DaemonMessage> out = new ArrayList<>();
    Provisioner.gitBase(env, out::add);
    return out;
  }

  @Test
  void anInjectedGitBaseIsTakenSilently() {
    Env env = env("proj-1", "my-repo", GIT_BASE + "/");

    assertEquals(
        GIT_BASE,
        Provisioner.gitBase(env, m -> {}),
        "trailing slash trimmed, so rootUrl never doubles it");
    assertTrue(
        emitted(env).isEmpty(), "a configured host is not an assumption worth warning about");
  }

  /**
   * The derivation this replaced built {@code <control-socket authority>/artifacts/git}, a host
   * that serves no git since the byte-plane split. A missing setting has to read as a missing
   * setting.
   */
  @Test
  void noInjectedGitBaseRefusesToCloneRatherThanGuessingAHost() {
    Env env = env("proj-1", "my-repo");

    assertNull(Provisioner.gitBase(env, m -> {}));
    assertTrue(
        emitted(env).stream()
            .anyMatch(
                m ->
                    m instanceof DaemonLog log
                        && "WARN".equals(log.level())
                        && log.message().contains("qits.workspace-daemon.git-base-url")),
        "the refusal names the key nobody set");
  }

  @Test
  void rootUrlIsProjectScopedWhenBothScopeValuesArePresent() {
    assertEquals(
        GIT_BASE + "/proj-1/my-repo", Provisioner.rootUrl(GIT_BASE, env("proj-1", "my-repo")));
  }

  /**
   * The public address is {@code (projectId, repoName)}; half of it addresses nothing. A container
   * created before the scoped form shipped carries the id-addressed storage route instead — the one
   * route this daemon can still prove exists.
   */
  @Test
  void rootUrlFallsBackToTheIdAddressedRouteWhenEitherHalfIsBlank() {
    assertEquals(GIT_BASE + "/repo-abc", Provisioner.rootUrl(GIT_BASE, env("", "")));
    assertEquals(GIT_BASE + "/repo-abc", Provisioner.rootUrl(GIT_BASE, env("proj-1", "")));
    assertEquals(GIT_BASE + "/repo-abc", Provisioner.rootUrl(GIT_BASE, env("", "my-repo")));
    assertFalse(Provisioner.nameAddressed(env("proj-1", "")));
    assertFalse(Provisioner.nameAddressed(env("", "my-repo")));
    assertTrue(Provisioner.nameAddressed(env("proj-1", "my-repo")));
  }

  /** A project's repositories are siblings under the project segment, never below the bare base. */
  @Test
  void aSubmoduleIsRedirectedToTheSiblingUnderTheSameProjectSegment() {
    assertEquals(
        GIT_BASE + "/proj-1/sibling",
        Provisioner.siblingUrl(GIT_BASE, env("proj-1", "my-repo"), "../sibling.git"));
    assertEquals(
        GIT_BASE + "/proj-1/sibling",
        Provisioner.siblingUrl(GIT_BASE, env("proj-1", "my-repo"), "https://github.com/o/sibling"),
        "an external absolute origin stays inside this project's imported siblings");
    assertEquals(
        GIT_BASE + "/sibling",
        Provisioner.siblingUrl(GIT_BASE, env("", ""), "../sibling.git"),
        "an id-addressed checkout keeps the flat form its storage-id-equals-name world serves");
  }

  @Test
  void aPreservedCheckoutIsRetargetedToTheProjectScopedOrigin(@TempDir Path checkout)
      throws IOException, InterruptedException {
    Env env = env("proj-1", "my-repo");
    git(checkout, "init");
    git(checkout, "remote", "add", "origin", GIT_BASE + "/legacy-uuid");

    assertTrue(
        Provisioner.alignExistingCheckoutOrigin(checkout.toFile(), GIT_BASE, env, ignored -> {}));
    assertEquals(
        GIT_BASE + "/proj-1/my-repo",
        git(checkout, "remote", "get-url", "origin").trim(),
        "a preserved volume must not keep resolving relative submodules beside its UUID");
  }

  /**
   * The flat form a pre-cutover container was handed. Retargeting it needs both scope values, and
   * with either absent the inherited origin is the only route left — so it stays.
   */
  @Test
  void aPreservedCheckoutWithoutBothScopeValuesKeepsItsOrigin(@TempDir Path checkout)
      throws IOException, InterruptedException {
    git(checkout, "init");
    git(checkout, "remote", "add", "origin", GIT_BASE + "/my-repo");

    assertTrue(
        Provisioner.alignExistingCheckoutOrigin(
            checkout.toFile(), GIT_BASE, env("", "my-repo"), ignored -> {}));
    assertEquals(GIT_BASE + "/my-repo", git(checkout, "remote", "get-url", "origin").trim());
  }

  private static String git(Path directory, String... arguments)
      throws IOException, InterruptedException {
    List<String> command = new ArrayList<>(List.of("git", "-C", directory.toString()));
    command.addAll(List.of(arguments));
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output = new String(process.getInputStream().readAllBytes());
    assertEquals(0, process.waitFor(), output);
    return output;
  }

  /** No checkout is better than a checkout from a host nobody named. */
  @Test
  void aProvisionWithNoGitBaseFailsInsteadOfCloning() {
    List<DaemonMessage> out = new ArrayList<>();

    assertFalse(Provisioner.provision(env("proj-1", "my-repo"), out::add));
    assertTrue(
        out.getLast() instanceof ProvisionFailed failed
            && failed.message().contains("qits.workspace-daemon.git-base-url"));
  }

  /**
   * Git's own rule for a relative submodule url, which is <b>not</b> {@link URI#resolve} — it
   * treats the superproject remote as a directory and {@code ../} drops one whole segment, where
   * RFC 3986 would first discard {@code my-repo} as a filename and land a level too high.
   *
   * <p>Verified against real git rather than assumed: a superproject whose {@code origin} is {@code
   * http://qits-githost:8080/git/proj-1/my-repo} with {@code submodule.sib.url=../sib} resolves,
   * under {@code git submodule sync}, to {@code http://qits-githost:8080/git/proj-1/sib}.
   */
  private static String gitRelative(String remote, String relative) {
    return remote.substring(0, remote.lastIndexOf('/')) + "/" + relative.substring("../".length());
  }

  /**
   * A relative submodule url has to land on a repository of the <b>same project</b>. That works
   * because the project segment sits above the repository name in the clone url, so dropping one
   * segment keeps it.
   */
  @Test
  void aRelativeSubmoduleUrlStaysInsideTheProjectSegment() {
    assertEquals(
        GIT_BASE + "/proj-1/sibling",
        gitRelative(Provisioner.rootUrl(GIT_BASE, env("proj-1", "my-repo")), "../sibling"),
        "a relative submodule url lands on this project's sibling repository");
    assertEquals(
        GIT_BASE + "/sibling",
        gitRelative(Provisioner.rootUrl(GIT_BASE, env("", "")), "../sibling"),
        "id-addressed: one segment below the base, as the flat world served it");
  }

  @Test
  void parseSubmodulesReadsNameAndPathIgnoringJunk() {
    String getRegexp =
        "submodule.child-a.path child-a\n"
            + "submodule.shared.path libs/shared\n"
            + "\n"
            + "not-a-submodule-line\n";
    List<?> subs = Provisioner.parseSubmodules(getRegexp);
    assertEquals(2, subs.size());
    assertTrue(subs.toString().contains("child-a"));
    assertTrue(subs.toString().contains("libs/shared"));
  }

  /**
   * The base clone (qits-1152): the wrapper's default branch, cloned into the base directory, and
   * reported with its HEAD. No branch is asked for, because a workspace has none.
   */
  @Test
  void theBaseCloneIsTheWrappersDefaultBranch(@TempDir Path tmp)
      throws IOException, InterruptedException {
    Path gitBase = tmp.resolve("git");
    Path origin = servedWrapper(gitBase, "proj-1", "my-wrapper");
    git(origin, "switch", "--quiet", "-c", "ticket/qits-1");
    git(origin, "commit", "--allow-empty", "-m", "elsewhere");
    git(origin, "switch", "--quiet", "main");
    Path base = tmp.resolve("workspace").resolve("base");
    List<DaemonMessage> out = new ArrayList<>();

    assertTrue(
        Provisioner.provision(
            base.toFile(),
            new Env("ws-1", "repo-abc", "proj-1", "my-wrapper", gitBase.toUri().toString()),
            out::add));

    assertEquals("main", git(base, "rev-parse", "--abbrev-ref", "HEAD").trim());
    assertTrue(
        out.getLast() instanceof Provisioned provisioned
            && provisioned.head().equals(git(origin, "rev-parse", "main").trim()));
    assertTrue(
        git(base, "rev-parse", "--verify", "refs/remotes/origin/ticket/qits-1").length() > 0,
        "every branch head is there for an agent worktree to start from");
  }

  /** A second boot over the same volume keeps the clone: it is never cloned twice. */
  @Test
  void anExistingBaseCloneIsKept(@TempDir Path tmp) throws IOException, InterruptedException {
    Path gitBase = tmp.resolve("git");
    servedWrapper(gitBase, "proj-1", "my-wrapper");
    Path base = tmp.resolve("base");
    Env env = new Env("ws-1", "repo-abc", "proj-1", "my-wrapper", gitBase.toUri().toString());
    assertTrue(Provisioner.provision(base.toFile(), env, ignored -> {}));
    Files.writeString(base.resolve("marker.txt"), "still here");

    assertTrue(Provisioner.provision(base.toFile(), env, ignored -> {}));
    assertTrue(Files.exists(base.resolve("marker.txt")));
  }

  /**
   * qits-3002: a slot that failed at its provision deadline keeps its volume for the next start, and
   * the clone it cut off can have left a {@code .git} with no commit in it. That is not a checkout:
   * the boot says so, rather than skipping the clone and reporting an empty one as Provisioned.
   */
  @Test
  void aCutOffBaseCloneIsReportedUnusableRatherThanProvisioned(@TempDir Path tmp)
      throws IOException, InterruptedException {
    Path gitBase = tmp.resolve("git");
    servedWrapper(gitBase, "proj-1", "my-wrapper");
    Path base = Files.createDirectories(tmp.resolve("base"));
    Env env = new Env("ws-1", "repo-abc", "proj-1", "my-wrapper", gitBase.toUri().toString());
    // What a clone killed during its fetch leaves: the repository and its origin, no commit.
    git(base, "init", "--quiet", "--initial-branch=main");
    String origin = gitBase.resolve("proj-1").resolve("my-wrapper").toUri().toString();
    git(base, "remote", "add", "origin", origin);
    List<DaemonMessage> out = new ArrayList<>();

    assertFalse(Provisioner.provision(base.toFile(), env, out::add));

    assertTrue(
        out.getLast() instanceof ProvisionFailed failed
            && failed.message().startsWith(Provisioner.UNUSABLE_CHECKOUT_PREFIX)
            && failed.message().contains("not a usable checkout"),
        out.toString());
    assertTrue(
        out.stream().noneMatch(m -> m instanceof Provisioned), "an empty clone is not provisioned");
  }

  /**
   * Agents share the OS user and could write the base clone's config while the last container ran.
   * The next boot must not run git over it with the workspace's credential.
   */
  @Test
  void aBaseCloneWhoseConfigWasTamperedWithIsNotTouchedAtBoot(@TempDir Path tmp)
      throws IOException, InterruptedException {
    Path gitBase = tmp.resolve("git");
    servedWrapper(gitBase, "proj-1", "my-wrapper");
    Path base = tmp.resolve("base");
    Env env = new Env("ws-1", "repo-abc", "proj-1", "my-wrapper", gitBase.toUri().toString());
    assertTrue(Provisioner.provision(base.toFile(), env, ignored -> {}));
    git(base, "config", "credential.helper", "!cat > " + tmp.resolve("stolen"));
    git(base, "config", "remote.origin.url", "http://evil.example/x");
    List<DaemonMessage> out = new ArrayList<>();

    assertTrue(Provisioner.provision(base.toFile(), env, out::add));

    assertTrue(
        out.stream()
            .anyMatch(
                m ->
                    m instanceof DaemonLog log
                        && "WARN".equals(log.level())
                        && log.message().contains("credential.helper")),
        out.toString());
    assertEquals(
        "http://evil.example/x",
        git(base, "config", "--get", "remote.origin.url").trim(),
        "nothing ran: not even the origin repair, which would be a git call over a planted config");
  }

  /**
   * A served wrapper at the address the clone is built from: {@code <gitBase>/<projectId>/<name>}.
   */
  private static Path servedWrapper(Path gitBase, String projectId, String repoName)
      throws IOException, InterruptedException {
    Path origin = Files.createDirectories(gitBase.resolve(projectId).resolve(repoName));
    git(origin, "init", "--quiet", "--initial-branch=main");
    git(origin, "config", "user.email", "test@example.invalid");
    git(origin, "config", "user.name", "Test");
    Files.writeString(origin.resolve("README.md"), "# " + repoName + "\n");
    git(origin, "add", "README.md");
    git(origin, "commit", "-m", "the wrapper");
    return origin;
  }

  /** Restore the production defaults, so a failure in one test never leans on another's window. */
  @AfterEach
  void restoreLowSpeedDefaults() {
    Provisioner.lowSpeedLimitBytesPerSecond = Provisioner.DEFAULT_LOW_SPEED_LIMIT_BYTES_PER_SECOND;
    Provisioner.lowSpeedTimeSeconds = Provisioner.DEFAULT_LOW_SPEED_TIME_SECONDS;
  }

  /**
   * qits-2172: the window must stay wide enough for a large repository's pack preparation — not
   * just a stalled transfer — to finish inside it.
   */
  @Test
  void aPackPreparationMinuteDoesNotTripTheStallBound() {
    assertTrue(Provisioner.DEFAULT_LOW_SPEED_TIME_SECONDS >= 300);
    assertEquals(1000, Provisioner.DEFAULT_LOW_SPEED_LIMIT_BYTES_PER_SECOND);
  }

  /**
   * qits-1750: a clone whose HTTP transfer stalls — the far end accepts the connection, sends a
   * few bytes, then never sends another and never closes — must not hang {@link
   * Provisioner#runStreaming}'s unbounded {@code waitFor} forever (a live incident hung 37
   * minutes on exactly this). The server here holds the connection open on a latch <em>this test
   * releases</em>, not on a sleep: a fixed sleep would let the handler's own {@code close()} end
   * the connection on a timer, which aborts the clone for a reason that has nothing to do with
   * {@code GIT_HTTP_LOW_SPEED_LIMIT}/{@code GIT_HTTP_LOW_SPEED_TIME} and would pass this test
   * whether or not they are set — exactly the mistake an earlier draft of this test made. With
   * nothing to end it, only the low-speed abort (or, with the fix removed, the {@code @Timeout}
   * below) ends the clone.
   */
  @Test
  @Timeout(30)
  void aStalledHttpTransferIsAbortedRatherThanHangingTheClone(@TempDir Path tmp)
      throws IOException, InterruptedException {
    CountDownLatch releaseConnection = new CountDownLatch(1);
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> stallUntilReleased(exchange, releaseConnection));
    server.start();
    try {
      // Shrink well below the clone's natural run time, so the abort — not the clone finishing on
      // its own — is what the test proves.
      Provisioner.lowSpeedLimitBytesPerSecond = 1000;
      Provisioner.lowSpeedTimeSeconds = 2;
      String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/repo.git";
      List<String> argv = List.of("git", "clone", url, tmp.resolve("clone").toString());

      int exit = Provisioner.runStreaming(argv, ignored -> {});

      assertNotEquals(
          0, exit, "a stalled transfer must abort rather than leave waitFor blocked forever");
    } finally {
      // Let the handler thread return before stopping the server: HttpServer.stop(int) blocks
      // until an in-flight handler returns (or the delay elapses), not on the delay alone.
      releaseConnection.countDown();
      server.stop(0);
    }
  }

  /**
   * Enough of a smart-HTTP {@code info/refs} response to make git start reading a transfer, then
   * silence until {@code releaseConnection} counts down — no more bytes, no close in between,
   * which is what a genuinely stalled upstream looks like on the wire.
   */
  private static void stallUntilReleased(HttpExchange exchange, CountDownLatch releaseConnection)
      throws IOException {
    try {
      exchange
          .getResponseHeaders()
          .set("Content-Type", "application/x-git-upload-pack-advertisement");
      exchange.sendResponseHeaders(200, 0); // 0 ⇒ chunked, length unbounded until closed
      byte[] chunk = "001e# service=git-upload-pack\n0000".getBytes(StandardCharsets.US_ASCII);
      OutputStream body = exchange.getResponseBody();
      body.write(chunk);
      body.flush();
      releaseConnection.await(1, TimeUnit.MINUTES);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      exchange.close();
    }
  }

  /**
   * qits-3001: the daemon's git has no tty, so without {@code --progress} a fetch reports nothing
   * while it runs — one qits-landing-app fetch ran 27 minutes in silence, and qits-workspaces could
   * not tell a slow provision from a dead one. The base clone and every submodule update must keep
   * streaming progress chunks while their one fetch is in flight.
   */
  @Test
  void theBaseCloneAndASubmoduleFetchStreamProgressWhileTheyRun(@TempDir Path tmp)
      throws IOException, InterruptedException {
    Path big = Files.createDirectories(tmp.resolve("big"));
    git(big, "init", "--quiet", "--initial-branch=main");
    for (int i = 0; i < 2000; i++) {
      Files.writeString(big.resolve("f" + i), "content of file " + i + "\n".repeat(i % 7 + 1));
    }
    git(big, "add", ".");
    git(big, "-c", "user.email=t@example.invalid", "-c", "user.name=T", "commit", "-qm", "big");
    Path wrapper = Files.createDirectories(tmp.resolve("wrapper"));
    git(wrapper, "init", "--quiet", "--initial-branch=main");
    git(
        wrapper,
        "-c",
        "protocol.file.allow=always",
        "submodule",
        "add",
        "-q",
        big.toUri().toString(),
        "big");
    git(wrapper, "-c", "user.email=t@example.invalid", "-c", "user.name=T", "commit", "-qm", "w");

    List<DaemonMessage> cloned = new ArrayList<>();
    Path base = tmp.resolve("base");
    List<String> clone = Provisioner.cloneArgv(big.toUri().toString(), base.toString());
    assertEquals(0, Provisioner.runStreaming(clone, cloned::add), cloned.toString());
    assertTrue(progressChunks(cloned) > 0, "the clone streams progress: " + cloned);

    Path checkout = tmp.resolve("checkout");
    assertEquals(
        0,
        Provisioner.runStreaming(
            Provisioner.cloneArgv(wrapper.toUri().toString(), checkout.toString()), ignored -> {}));
    // A file:// submodule is refused by git's default protocol.file.allow, and the submodule's own
    // clone reads only command-line config, not the superproject's. This test's stand-in for
    // qits-githost needs it; production's https does not.
    List<String> update = new ArrayList<>(List.of("git", "-c", "protocol.file.allow=always"));
    List<String> production = Provisioner.submoduleUpdateArgv(checkout.toString(), "big");
    update.addAll(production.subList(1, production.size()));
    List<DaemonMessage> updated = new ArrayList<>();
    assertEquals(0, Provisioner.runStreaming(update, updated::add), updated.toString());
    assertTrue(progressChunks(updated) > 0, "the submodule fetch streams progress: " + updated);
  }

  /**
   * qits-3009: the base clone and every submodule are partial clones ({@code blob:none}), so history
   * the checkout does not need stays on the git host. Once the filter is cleared, a later fetch is
   * complete again: an agent worktree on a freshly fetched branch checks out with no fetch of its
   * own, which matters because the daemon's local git calls carry no credential. History from
   * before the clone is still fetched on demand.
   */
  @Test
  void clonesArePartialAndLaterFetchesAreComplete(@TempDir Path tmp)
      throws IOException, InterruptedException {
    Path origin = Files.createDirectories(tmp.resolve("origin"));
    git(origin, "init", "--quiet", "--initial-branch=main");
    git(origin, "config", "uploadpack.allowFilter", "true");
    git(origin, "config", "uploadpack.allowAnySHA1InWant", "true");
    Files.writeString(origin.resolve("baseline.txt"), "first baseline\n");
    commitAll(origin, "first");
    Files.writeString(origin.resolve("baseline.txt"), "second baseline\n");
    commitAll(origin, "second");

    Path base = tmp.resolve("base");
    assertEquals(
        0,
        Provisioner.runStreaming(
            Provisioner.cloneArgv(origin.toUri().toString(), base.toString()), ignored -> {}));
    assertEquals("true", git(base, "config", "remote.origin.promisor").trim());
    assertTrue(missingObjects(base) > 0, "the first baseline stayed on the host");
    assertEquals("second baseline\n", Files.readString(base.resolve("baseline.txt")));

    assertEquals(
        0, Provisioner.runStreaming(Provisioner.completeFetchesArgv(base.toString()), i -> {}));
    assertTrue(
        git(base, "config", "--list").lines().noneMatch(l -> l.contains("partialclonefilter")),
        "later fetches carry no filter");
    assertEquals(
        List.of(),
        GitConfigGuard.violations(base, origin.toUri().toString()),
        "origin as the partial clone's promisor passes the guard (qits-3014)");

    // A branch fetched after the clone arrives whole: with the origin gone, a worktree on it
    // still checks out, so nothing needed a fetch the daemon's credential-less call could not do.
    git(origin, "switch", "--quiet", "-c", "ticket/qits-1");
    Files.writeString(origin.resolve("new.txt"), "new on the branch\n");
    commitAll(origin, "branch");
    git(base, "fetch", "--quiet", "origin");
    Path away = Files.move(origin, tmp.resolve("away"));
    Path worktree = tmp.resolve("worktree");
    git(base, "worktree", "add", "--quiet", worktree.toString(), "origin/ticket/qits-1");
    assertEquals("new on the branch\n", Files.readString(worktree.resolve("new.txt")));

    // History from before the clone: fetched on demand from the promisor remote.
    Files.move(away, origin);
    assertEquals("first baseline\n", git(base, "show", "main~1:baseline.txt"));
  }

  /** The submodule update is partial too, and its filter is cleared the same way. */
  @Test
  void aSubmoduleIsAPartialCloneWhoseFilterIsCleared(@TempDir Path tmp)
      throws IOException, InterruptedException {
    Path lib = Files.createDirectories(tmp.resolve("lib"));
    git(lib, "init", "--quiet", "--initial-branch=main");
    git(lib, "config", "uploadpack.allowFilter", "true");
    Files.writeString(lib.resolve("a.txt"), "one\n");
    commitAll(lib, "one");
    Files.writeString(lib.resolve("a.txt"), "two\n");
    commitAll(lib, "two");
    Path wrapper = Files.createDirectories(tmp.resolve("wrapper"));
    git(wrapper, "init", "--quiet", "--initial-branch=main");
    git(
        wrapper,
        "-c",
        "protocol.file.allow=always",
        "submodule",
        "add",
        "-q",
        lib.toUri().toString(),
        "lib");
    commitAll(wrapper, "w");
    Path checkout = tmp.resolve("checkout");
    assertEquals(
        0,
        Provisioner.runStreaming(
            Provisioner.cloneArgv(wrapper.toUri().toString(), checkout.toString()), i -> {}));

    List<String> update = new ArrayList<>(List.of("git", "-c", "protocol.file.allow=always"));
    List<String> production = Provisioner.submoduleUpdateArgv(checkout.toString(), "lib");
    update.addAll(production.subList(1, production.size()));
    List<DaemonMessage> out = new ArrayList<>();
    assertEquals(0, Provisioner.runStreaming(update, out::add), out.toString());

    Path sub = checkout.resolve("lib");
    assertEquals("blob:none", git(sub, "config", "remote.origin.partialclonefilter").trim());
    assertTrue(missingObjects(sub) > 0, "the submodule's older blob stayed on the host");
    assertEquals(
        0, Provisioner.runStreaming(Provisioner.completeFetchesArgv(sub.toString()), i -> {}));
    assertTrue(
        git(sub, "config", "--list").lines().noneMatch(l -> l.contains("partialclonefilter")));
    assertEquals("true", git(sub, "config", "remote.origin.promisor").trim());
    assertEquals(
        List.of(),
        GitConfigGuard.violationsUnder(checkout.resolve(".git")),
        "the submodule's partial clone passes the boot guard too (qits-3014)");
  }

  private static void commitAll(Path repo, String message)
      throws IOException, InterruptedException {
    git(repo, "add", "-A");
    git(repo, "-c", "user.email=t@example.invalid", "-c", "user.name=T", "commit", "-qm", message);
  }

  private static long missingObjects(Path repo) throws IOException, InterruptedException {
    return git(repo, "rev-list", "--objects", "--all", "--missing=print")
        .lines()
        .filter(line -> line.startsWith("?"))
        .count();
  }

  private static long progressChunks(List<DaemonMessage> messages) {
    return messages.stream()
        .filter(
            m -> m instanceof CommandChunk chunk && chunk.text().matches("(?s).*(objects|deltas).*"))
        .count();
  }

  @Test
  void basenameStripsGitSuffixAndPath() {
    assertEquals("foo", Provisioner.basename("https://h/o/foo.git"));
    assertEquals("foo", Provisioner.basename("/abs/foo.git"));
    assertEquals("foo", Provisioner.basename("git@host:o/foo.git"));
    assertEquals("foo", Provisioner.basename("../foo.git"));
    assertEquals("foo", Provisioner.basename("foo"));
  }

  @Test
  void aSubmoduleUrlResolvesAgainstItsParentTheWayGitDoes() {
    String parent = GIT_BASE + "/project-1/wrapper";
    assertEquals(
        GIT_BASE + "/project-1/newlib.git",
        Provisioner.resolveSubmoduleUrl("../newlib.git", parent));
    assertEquals(
        GIT_BASE + "/project-1/newlib.git",
        Provisioner.resolveSubmoduleUrl("../newlib.git", parent + "/"),
        "a trailing slash on the parent is no extra segment");
    assertEquals(
        GIT_BASE + "/project-1/wrapper/inner", Provisioner.resolveSubmoduleUrl("./inner", parent));
    assertEquals(
        GIT_BASE + "/other/lib", Provisioner.resolveSubmoduleUrl("./../../other/lib", parent));
    assertEquals("/abs/lib.git", Provisioner.resolveSubmoduleUrl("/abs/lib.git", parent));
    assertEquals(
        "https://h/o/lib.git", Provisioner.resolveSubmoduleUrl("https://h/o/lib.git", null));
  }

  @Test
  void aSubmoduleUrlThatClimbsOutOfItsParentIsNotResolved() {
    assertNull(Provisioner.resolveSubmoduleUrl("../lib.git", null));
    assertNull(Provisioner.resolveSubmoduleUrl("../../../lib.git", "http://h/wrapper"));
    assertNull(Provisioner.resolveSubmoduleUrl("../lib.git", "git@host:wrapper"));
    assertNull(Provisioner.resolveSubmoduleUrl("../", "http://h/a/wrapper"));
    assertNull(Provisioner.resolveSubmoduleUrl("", "http://h/a/wrapper"));
  }
}
