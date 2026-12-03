package eu.wohlben.qits.workspacedaemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * qits-3014: a promisor remote other than origin is a place a credentialed lazy fetch would go, so
 * the guard denies one, while the partial clone the provisioner makes of origin passes.
 */
class GitConfigGuardTest {

  private static final String ORIGIN_URL = "http://githost.invalid/proj/repo";

  @TempDir Path tmp;
  Path repo;

  @BeforeEach
  void aPartialCloneOfOrigin() throws Exception {
    repo = tmp.resolve("repo");
    git(tmp, "init", "--quiet", repo.toString());
    // What `git clone --filter=blob:none` writes, once the provisioner cleared the filter.
    git(repo, "config", "remote.origin.url", ORIGIN_URL);
    git(repo, "config", "remote.origin.promisor", "true");
    git(repo, "config", "core.repositoryformatversion", "1");
    git(repo, "config", "extensions.partialclone", "origin");
  }

  @Test
  void originAsTheOnlyPromisorPasses() {
    assertEquals(List.of(), GitConfigGuard.violations(repo, ORIGIN_URL));
    assertEquals(List.of(), GitConfigGuard.violationsUnder(repo.resolve(".git")));
  }

  @Test
  void anotherRemoteMarkedPromisorIsDeniedWhateverItsValue() throws Exception {
    git(repo, "config", "remote.elsewhere.url", "http://elsewhere.invalid/x");
    git(repo, "config", "remote.elsewhere.promisor", "false");

    assertEquals(List.of("remote.elsewhere.promisor"), GitConfigGuard.violations(repo, ORIGIN_URL));
  }

  @Test
  void anotherRemotesPartialCloneFilterIsDenied() throws Exception {
    git(repo, "config", "remote.elsewhere.partialclonefilter", "blob:none");

    assertEquals(
        List.of("remote.elsewhere.partialclonefilter"),
        GitConfigGuard.violations(repo, ORIGIN_URL));
  }

  @Test
  void aRemoteNamedLikeOriginInAnotherCaseIsAnotherRemote() throws Exception {
    git(repo, "config", "remote.ORIGIN.promisor", "true");

    assertEquals(List.of("remote.origin.promisor"), GitConfigGuard.violations(repo, ORIGIN_URL));
  }

  @Test
  void extensionsPartialCloneNamingAnotherRemoteIsDenied() throws Exception {
    for (String other : List.of("elsewhere", "ORIGIN")) {
      git(repo, "config", "extensions.partialclone", other);

      assertEquals(
          List.of("extensions.partialclone"), GitConfigGuard.violations(repo, ORIGIN_URL), other);
    }
  }

  @Test
  void aValuelessKeyIsCheckedLikeOneWithAValue() throws Exception {
    // `[remote "elsewhere"] promisor` with no `=`: git reads it as true.
    Files.writeString(
        repo.resolve(".git/config"), "[remote \"elsewhere\"]\n\tpromisor\n", StandardOpenOption.APPEND);

    assertEquals(List.of("remote.elsewhere.promisor"), GitConfigGuard.violations(repo, ORIGIN_URL));
    assertTrue(
        GitConfigGuard.violationsUnder(repo.resolve(".git")).stream()
            .anyMatch(v -> v.equals("config: remote.elsewhere.promisor")));
  }

  @Test
  void aValueSpanningLinesIsNotReadAsKeysOfItsOwn() throws Exception {
    git(repo, "config", "user.name", "Somebody\nremote.elsewhere.promisor=true\nhttp.proxy=x");

    assertEquals(List.of(), GitConfigGuard.violations(repo, ORIGIN_URL));
  }

  @Test
  void aSecondRemoteThatIsNoPromisorIsAllowed() throws Exception {
    git(repo, "config", "remote.upstream.url", "http://elsewhere.invalid/x");
    git(repo, "config", "remote.upstream.fetch", "+refs/heads/*:refs/remotes/upstream/*");

    assertEquals(List.of(), GitConfigGuard.violations(repo, ORIGIN_URL));
  }

  @Test
  void aDeniedKeyInAWorktreeConfigIsFoundToo() throws Exception {
    git(repo, "config", "extensions.worktreeConfig", "true");
    git(repo, "config", "--worktree", "remote.elsewhere.promisor", "true");

    assertEquals(List.of("remote.elsewhere.promisor"), GitConfigGuard.violations(repo, ORIGIN_URL));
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
}
