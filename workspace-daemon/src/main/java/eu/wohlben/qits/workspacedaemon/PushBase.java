package eu.wohlben.qits.workspacedaemon;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Where pushes go when that is not the clone base (qits-3148): {@code
 * qits.workspace-daemon.git-push-url} ({@code QITS_WORKSPACE_DAEMON_GIT_PUSH_URL}), which
 * qits-workspaces sets at every container creation from the {@code githost-go-writes} toggle, so
 * agent reads and writes can sit on different githosts. Remove with qits-3168.
 *
 * <p>The rule is {@code url.<push base>/.pushInsteadOf=<clone base>/}, never a {@code pushurl}.
 * git rewrites an explicit {@code pushurl} with the {@code insteadOf} rules too, and on a runner
 * node with the node mirror the routing file ({@code /run/qits-node/gitconfig}, included from the
 * global config) maps today's githost base to the read-only mirror, so a {@code pushurl} there
 * would push to the mirror. A {@code pushInsteadOf} result is used as is. git also ignores {@code
 * pushInsteadOf} for a remote with an explicit {@code pushurl}, so none is set ({@link
 * GitConfigGuard} keeps one out of the repository config). On a mirrored node the routing file's
 * own {@code pushInsteadOf} for the clone base is read first and wins the tie with this one; it
 * names the base the writes toggle names. Elsewhere this rule applies.
 *
 * <p>Two places carry the rule: the daemon's own pushes, on the command line ({@link #options}),
 * and every harness the daemon starts for an agent, in its environment ({@link #environment}),
 * because agents push with their own git too. Unset, blank or equal to the clone base, nothing is
 * added and every push is as before.
 */
record PushBase(String cloneBase, String pushBase) {

  static final PushBase NONE = new PushBase("", "");

  static PushBase of(String cloneBase, String pushBase) {
    return new PushBase(normal(cloneBase), normal(pushBase));
  }

  private static String normal(String base) {
    return base == null || base.isBlank() ? "" : Provisioner.trimTrailingSlash(base.trim());
  }

  /** Whether a push needs a rule: both bases set and different. */
  boolean moves() {
    return !cloneBase.isEmpty() && !pushBase.isEmpty() && !pushBase.equals(cloneBase);
  }

  /** The config key of the rule: {@code url.<push base>/.pushInsteadOf}. */
  String key() {
    return "url." + pushBase + "/.pushInsteadOf";
  }

  /** The config value of the rule: {@code <clone base>/}. */
  String value() {
    return cloneBase + "/";
  }

  /** The git options a daemon push runs with: none, or the rule. */
  List<String> options() {
    return moves() ? List.of("-c", key() + "=" + value()) : List.of();
  }

  /**
   * {@code env} with the rule appended as the next {@code GIT_CONFIG_KEY_<n>} / {@code
   * GIT_CONFIG_VALUE_<n>} pair, after any pairs it or the process ({@code inherited}) already
   * declare, and {@code GIT_CONFIG_COUNT} raised by one. Unchanged when no rule is needed, or when
   * the existing count is not a number (git refuses that anyway, and a guess would hide pairs).
   */
  Map<String, String> environment(Map<String, String> env, Function<String, String> inherited) {
    if (!moves()) {
      return env;
    }
    String count = env.get("GIT_CONFIG_COUNT");
    if (count == null) {
      count = inherited.apply("GIT_CONFIG_COUNT");
    }
    int n;
    try {
      n = count == null || count.isBlank() ? 0 : Integer.parseInt(count.trim());
    } catch (NumberFormatException e) {
      return env;
    }
    if (n < 0) {
      return env;
    }
    Map<String, String> out = new LinkedHashMap<>(env);
    out.put("GIT_CONFIG_KEY_" + n, key());
    out.put("GIT_CONFIG_VALUE_" + n, value());
    out.put("GIT_CONFIG_COUNT", String.valueOf(n + 1));
    return out;
  }
}
