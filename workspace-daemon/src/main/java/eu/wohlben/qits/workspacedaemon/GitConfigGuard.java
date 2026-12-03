package eu.wohlben.qits.workspacedaemon;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Refuses to talk to the git host from a repository whose config an agent could have turned against
 * a credential (qits-1152).
 *
 * <p>Agents share the OS user with the daemon, so they can write the base clone's config, which
 * every agent worktree shares. A {@code credential.helper} there would be handed the next agent's
 * token on {@code store}; an {@code http.proxy} or a {@code url.*.insteadOf} would carry it to
 * another address; a changed {@code remote.origin.url} would push one agent's branch with another
 * agent's credential to wherever it points. None of these is ever set by the daemon, so their
 * presence in a repository's own config ({@code --local}, {@code --worktree}) means somebody wrote
 * them: the daemon then fetches and pushes nothing in that repository and says so.
 *
 * <p>A promisor remote other than origin is denied too (qits-3014). Workspace clones are partial
 * (qits-3009), so a credentialed fetch or push that meets a missing object fetches it lazily, and
 * git asks every promisor remote: one marked by {@code remote.<name>.promisor} or {@code
 * remote.<name>.partialclonefilter}, and the one {@code extensions.partialclone} names. The
 * provisioner's clone makes origin the only one; a second would be handed the credential. A second
 * remote that is no promisor is allowed: the daemon's fetches and pushes name origin and never
 * reach it.
 *
 * <p>The global config ({@code GIT_CONFIG_GLOBAL}, root-owned in the image) and the system config
 * are trusted; {@link GitExec} points the global one at {@code /dev/null} when it is unset.
 */
final class GitConfigGuard {

  /** Key prefixes no repository config of the daemon's may carry; lower case, as git reports. */
  private static final List<String> DENIED =
      List.of(
          "url.",
          "http.",
          "https.",
          "credential",
          "include.",
          "includeif.",
          "core.sshcommand",
          "core.askpass",
          "core.gitproxy",
          "core.hookspath",
          "core.fsmonitor",
          "protocol.",
          "remote.origin.pushurl",
          "remote.origin.proxy",
          "remote.origin.uploadpack",
          "remote.origin.receivepack",
          "remote.origin.vcs");

  private GitConfigGuard() {}

  /**
   * What is wrong with {@code repository}'s own config, empty when nothing is.
   *
   * @param expectedOrigin the origin url the daemon set, or null to skip that check
   */
  static List<String> violations(Path repository, String expectedOrigin) {
    return violations(repository, expectedOrigin == null ? null : List.of(expectedOrigin));
  }

  /**
   * The same, for a repository whose origin may be any of several urls the daemon derived itself —
   * an agent-local checkout, whose origin git wrote in one of two spellings (qits-2166).
   *
   * @param acceptedOrigins the origin urls accepted, or null to skip that check
   */
  static List<String> violations(Path repository, Collection<String> acceptedOrigins) {
    List<String> found = new ArrayList<>();
    for (String scope : List.of("--local", "--worktree")) {
      GitExec.Out listed =
          GitExec.git(repository, "config", scope, "--includes", "--null", "--list");
      if (listed.ok()) {
        check(listed.stdout(), acceptedOrigins, found);
      }
    }
    return found.stream().distinct().toList();
  }

  /** Every {@code config} and {@code config.worktree} file under a git dir, checked as above. */
  static List<String> violationsUnder(Path gitDir) {
    List<String> found = new ArrayList<>();
    if (!Files.isDirectory(gitDir)) {
      return found;
    }
    try (Stream<Path> walk = Files.walk(gitDir, 12)) {
      for (Path file :
          walk.filter(Files::isRegularFile)
              .filter(
                  f ->
                      f.getFileName().toString().equals("config")
                          || f.getFileName().toString().equals("config.worktree"))
              .toList()) {
        GitExec.Out listed =
            GitExec.git(
                gitDir, "config", "--file", file.toString(), "--includes", "--null", "--list");
        List<String> here = new ArrayList<>();
        check(listed.stdout(), null, here);
        here.forEach(v -> found.add(gitDir.relativize(file) + ": " + v));
      }
    } catch (IOException e) {
      found.add("could not read " + gitDir + ": " + e.getMessage());
    }
    return found;
  }

  private static void check(
      String list, Collection<String> acceptedOrigins, List<String> found) {
    // `--null`: each entry ends in NUL and its key ends in a newline, so a value spanning lines
    // cannot pass for keys of its own. A valueless key (a bare `promisor` line, which git reads as
    // true) has no newline; the plain listing printed it with no `=`, which skipped it (qits-3014).
    for (String entry : list.split("\0")) {
      int nl = entry.indexOf('\n');
      String listed = nl < 0 ? entry : entry.substring(0, nl);
      if (listed.isBlank()) {
        continue;
      }
      String key = listed.toLowerCase(Locale.ROOT);
      String value = nl < 0 ? "" : entry.substring(nl + 1);
      if (denied(key, value) || foreignPromisor(listed, value)) {
        found.add(key);
      } else if (acceptedOrigins != null
          && key.equals("remote.origin.url")
          && !acceptedOrigins.contains(value)) {
        found.add("remote.origin.url");
      }
    }
  }

  /** Whether {@code key} (lower case) may not be set in a repository's own config. */
  static boolean denied(String key, String value) {
    for (String prefix : DENIED) {
      if (key.startsWith(prefix)) {
        return true;
      }
    }
    // A submodule update command runs on `submodule update`, which the base clone's boot runs.
    return key.startsWith("submodule.") && key.endsWith(".update") && value.startsWith("!");
  }

  /** The remote every clone of the daemon's is made from, and the only promisor it may have. */
  private static final String ORIGIN = "origin";

  /**
   * Whether {@code key}, as git lists it, makes a remote other than origin a promisor (qits-3014).
   * git lower-cases a key's section and variable but keeps its subsection, and remote names are
   * case-sensitive: {@code remote.ORIGIN.promisor} is another remote's, and {@code
   * extensions.partialclone=ORIGIN} names it.
   */
  static boolean foreignPromisor(String key, String value) {
    if (key.equalsIgnoreCase("extensions.partialclone")) {
      return !value.equals(ORIGIN);
    }
    int first = key.indexOf('.');
    int last = key.lastIndexOf('.');
    if (last <= first || !key.substring(0, first).equalsIgnoreCase("remote")) {
      return false;
    }
    String variable = key.substring(last + 1).toLowerCase(Locale.ROOT);
    return (variable.equals("promisor") || variable.equals("partialclonefilter"))
        && !key.substring(first + 1, last).equals(ORIGIN);
  }
}
