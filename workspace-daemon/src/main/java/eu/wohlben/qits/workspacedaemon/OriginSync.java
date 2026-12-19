package eu.wohlben.qits.workspacedaemon;

import eu.wohlben.qits.workspacedaemon.protocol.AgentBranchPushed;
import eu.wohlben.qits.workspacedaemon.protocol.DaemonMessage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.jboss.logging.Logger;

/**
 * Keeps the workspace in sync with the git host in both directions (qits-1152, D8, D22):
 *
 * <ul>
 *   <li><b>Fetch (origin → base clone).</b> {@code git fetch --prune origin} in the base clone and
 *       in every submodule, branches and tags (the tags under {@code refs/origin-tags}, qits-1688),
 *       on a timer and whenever the host hints that a ref moved ({@code PullBranch}). Only
 *       remote-tracking refs move; the base clone's working tree is never touched, so a dirty tree
 *       can never block it. Agent worktrees share these refs, so a fresh {@code origin/main} is
 *       there for every agent at once.
 *   <li><b>Auto-push (agent branches → origin).</b> Every agent branch with commits no remote
 *       branch or tag has is pushed, the wrapper branch and any branch an agent made in a submodule
 *       alike, each with <em>that agent's</em> credential. Each push is reported as an {@link
 *       AgentBranchPushed}. The default branch is never pushed, and a commit on a detached HEAD is
 *       not pushed at all; the cleanup check reports it.
 *   <li><b>Agent-local repositories (qits-1886).</b> A repository that becomes a submodule during
 *       the session — {@code git submodule add} or {@code git submodule update --init} in an
 *       agent's wrapper worktree — is in neither the base clone's HEAD nor its worktree lists: git
 *       makes it a standalone clone under the wrapper worktree's git dir ({@code
 *       <base>/.git/worktrees/<wt>/modules/<name>}). Each agent's wrapper {@code .gitmodules} is
 *       therefore read every cycle, and a declared path the base clone does not have that holds a
 *       checkout is fetched and its branch pushed like any other, as that agent only. Only
 *       submodules of the wrapper and, below them, of an accepted agent-local repository are
 *       walked; one an agent adds inside a base-clone submodule is not. A path the base clone does
 *       have counts too once the agent's own {@code update --init} cloned it there (no worktree of
 *       it was made for this agent); the worktree that was made is the base clone's, pushed through
 *       its worktree list and passed over here (qits-2166).
 * </ul>
 *
 * <p><b>Fetches and pushes run on two threads</b> (qits-2365), each a single-thread scheduler of
 * its own. They used to share one so a fetch and a push could never race for a ref lock, and the
 * price was that a fetch which stalled — the git host accepting a connection and never answering —
 * held every push of every agent behind it. The race that separation allows is narrow and already
 * handled: a push writes only {@code refs/remotes/origin/<branch>} in the local repository, after
 * the host accepted it, and a fetch writing the same ref at that moment makes one of the two fail
 * with {@code cannot lock ref}. That is classified transient: the push is retried, and the fetch
 * simply runs again on its next round. Two fetches, or two pushes, still never run at once.
 *
 * <p>A rejected push is classified: a lock or connection failure is retried with capped backoff
 * within the cycle, a non-fast-forward is left alone (never a force; the agent rewrote a pushed
 * branch, and only it can say what it meant). Any other failure, and a transient one that outlived
 * its in-cycle retries, is tried again on a later cycle without the head having to move, after a
 * backoff per branch head that doubles from {@link #FAILURE_BACKOFF_INITIAL_MS} up to {@link
 * #FAILURE_BACKOFF_MAX_MS}; a new head starts afresh. A push that timed out is not retried within
 * the cycle at all: a stall is not a lock, and retrying it would hold every other push for another
 * deadline. Every failure is a WARN naming the repository, the branch and git's message, repeated
 * for the same failure at most every {@link #WARN_INTERVAL_MS} (qits-2365: a refused push used to
 * be an INFO line once, and then nothing while the branch sat unpushed).
 *
 * <p>The push side polls rather than watches: one {@code git worktree list} per repository finds
 * every agent's branch and head at once, so the cost of a cycle does not grow with the number of
 * agents; only the agent-local walk is per agent, one {@code .gitmodules} read each and one git dir
 * lookup per declared checkout. A harness hook nudges a cycle at once, so a commit made in a turn
 * is pushed when the turn ends rather than at the next poll.
 */
final class OriginSync {

  private static final Logger LOG = Logger.getLogger(OriginSync.class);

  /** The outcome of one push. Package-private so a test can assert on it. */
  enum PushOutcome {
    PUSHED,
    DIVERGED,
    FAILED,
    RETRY_LATER
  }

  private enum Rejection {
    NON_FAST_FORWARD,
    TRANSIENT,
    FATAL
  }

  /**
   * The one name an agent's credential is read from in its start's {@code env}: the agent's own
   * token. Nothing else from that map reaches a git process of the daemon's.
   */
  static final String AGENT_CREDENTIAL = "QITS_TOKEN";

  /** One worktree of a repository, as {@code git worktree list --porcelain} reports it. */
  record Worktree(Path path, String head, String branch) {}

  /**
   * One repository a push or a fetch runs in: a base-clone repository, or an agent-local one
   * (qits-1886). {@code path} is its path in the wrapper, the key {@link #handled} and the log use;
   * {@code originUrl} its canonical origin, what its own submodules resolve against; {@code
   * origins} every origin {@link GitConfigGuard} accepts in its config, null for no check; {@code
   * where} names it in a log line.
   */
  private record Target(
      Path dir, String path, String name, String originUrl, List<String> origins, String where) {}

  private final AgentWorktrees worktrees;
  private final Function<String, Optional<Map<String, String>>> agentEnvironment;
  private final Consumer<DaemonMessage> emit;
  private final boolean autoPush;
  private final long fetchIntervalMs;
  private final long pushPollMs;
  private final long coalesceMs;
  private final int maxAttempts;
  private final long backoffInitialMs;
  private final long backoffMaxMs;

  /** How often an unchanged warning is repeated while its condition lasts. */
  static final long WARN_INTERVAL_MS = TimeUnit.MINUTES.toMillis(10);

  /** The first wait before a failed push of an unmoved head is tried again on a later cycle. */
  static final long FAILURE_BACKOFF_INITIAL_MS = TimeUnit.SECONDS.toMillis(30);

  /** The longest such wait. */
  static final long FAILURE_BACKOFF_MAX_MS = TimeUnit.MINUTES.toMillis(10);

  private final ScheduledExecutorService fetchScheduler =
      scheduler("workspace-daemon-origin-fetch");

  private final ScheduledExecutorService pushScheduler = scheduler("workspace-daemon-origin-push");

  /** Milliseconds on a monotonic clock; a test steps it instead of sleeping. */
  private final LongSupplier clock;
  private volatile java.util.function.Supplier<Optional<String>> standingAgent = Optional::empty;

  /**
   * The deadline of every fetch and push. Package-private and mutable only so a test can shorten
   * it; production never changes it.
   */
  volatile Duration gitTimeout = GitExec.TIMEOUT;

  private final AtomicBoolean fetchPending = new AtomicBoolean();
  private final AtomicBoolean pushPending = new AtomicBoolean();

  /**
   * The head last handled per (agent, repository path, branch): pushed, found to have nothing new,
   * or diverged from the host (never forced). A cycle skips a branch whose head has not moved
   * since.
   */
  private final Map<String, String> handled = new ConcurrentHashMap<>();

  /**
   * A head whose push failed, per (agent, repository path, branch): how often, and when it may be
   * tried again. A cycle passes over it until then; another head of the branch is tried at once.
   */
  private record Failing(String head, int failures, long retryAtMs) {}

  private final Map<String, Failing> failing = new ConcurrentHashMap<>();

  /** The last WARN per subject: what it said, and when. */
  private record Warning(String fingerprint, long atMs, int count) {}

  private final Map<String, Warning> warnings = new ConcurrentHashMap<>();

  private volatile boolean closed;

  /**
   * @param agentEnvironment the agent's harness environment — its credential — by agent id, or
   *     empty while the daemon has not been told it (after a restart, until the host starts the
   *     agent again). A branch of such an agent waits rather than being pushed as the workspace
   * @param fetchIntervalMs the periodic fetch; {@code <= 0} fetches only on a hint
   * @param pushPollMs the periodic push cycle; {@code <= 0} pushes only when nudged
   */
  OriginSync(
      AgentWorktrees worktrees,
      Function<String, Optional<Map<String, String>>> agentEnvironment,
      Consumer<DaemonMessage> emit,
      boolean autoPush,
      long fetchIntervalMs,
      long pushPollMs,
      long coalesceMs,
      int maxAttempts,
      long backoffInitialMs,
      long backoffMaxMs) {
    this(
        worktrees,
        agentEnvironment,
        emit,
        autoPush,
        fetchIntervalMs,
        pushPollMs,
        coalesceMs,
        maxAttempts,
        backoffInitialMs,
        backoffMaxMs,
        () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));
  }

  /** The same, on {@code clock} (milliseconds, monotonic): a test's, which it steps. */
  OriginSync(
      AgentWorktrees worktrees,
      Function<String, Optional<Map<String, String>>> agentEnvironment,
      Consumer<DaemonMessage> emit,
      boolean autoPush,
      long fetchIntervalMs,
      long pushPollMs,
      long coalesceMs,
      int maxAttempts,
      long backoffInitialMs,
      long backoffMaxMs,
      LongSupplier clock) {
    this.clock = clock;
    this.worktrees = worktrees;
    this.agentEnvironment = agentEnvironment;
    this.emit = emit;
    this.autoPush = autoPush;
    this.fetchIntervalMs = fetchIntervalMs;
    this.pushPollMs = pushPollMs;
    this.coalesceMs = Math.max(0, coalesceMs);
    this.maxAttempts = Math.max(1, maxAttempts);
    this.backoffInitialMs = Math.max(0, backoffInitialMs);
    this.backoffMaxMs = Math.max(this.backoffInitialMs, backoffMaxMs);
  }

  private static ScheduledExecutorService scheduler(String name) {
    return Executors.newSingleThreadScheduledExecutor(
        runnable -> {
          Thread thread = new Thread(runnable, name);
          thread.setDaemon(true);
          return thread;
        });
  }

  /** Wire the active standing agent lookup so {@code /workspace/worktrees} pushes and clean main fast-forwards run for it (qits-4213). */
  void setStandingAgent(java.util.function.Supplier<Optional<String>> standingAgent) {
    this.standingAgent = standingAgent == null ? Optional::empty : standingAgent;
  }

  /** Start the two timers. */
  void start() {
    if (fetchIntervalMs > 0) {
      fetchScheduler.scheduleWithFixedDelay(
          () -> guarded("fetch", this::fetchAll),
          fetchIntervalMs,
          fetchIntervalMs,
          TimeUnit.MILLISECONDS);
    }
    if (autoPush && pushPollMs > 0) {
      pushScheduler.scheduleWithFixedDelay(
          () -> guarded("push", this::pushCycle), pushPollMs, pushPollMs, TimeUnit.MILLISECONDS);
    }
  }

  /** The host says a ref moved: fetch now, ahead of the timer. Coalesced. */
  void requestFetch() {
    if (!closed && fetchPending.compareAndSet(false, true)) {
      submit(
          fetchScheduler,
          () -> {
            fetchPending.set(false);
            guarded("fetch", this::fetchAll);
          },
          0);
    }
  }

  /** Something may have been committed (a harness hook fired): push soon. Coalesced. */
  void nudge() {
    if (autoPush && !closed && pushPending.compareAndSet(false, true)) {
      submit(
          pushScheduler,
          () -> {
            pushPending.set(false);
            guarded("push", this::pushCycle);
          },
          coalesceMs);
    }
  }

  private void submit(ScheduledExecutorService scheduler, Runnable work, long delayMs) {
    try {
      scheduler.schedule(work, delayMs, TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.RejectedExecutionException shuttingDown) {
      LOG.debug("origin sync is shut down; request dropped");
    }
  }

  private void guarded(String what, Runnable work) {
    if (closed) {
      return;
    }
    // Throwable, not RuntimeException: anything a timer's task throws cancels the timer, and a
    // StackOverflowError in one cycle must not end every later one (qits-2365).
    try {
      work.run();
    } catch (Throwable e) {
      if (e instanceof Error) {
        LOG.warnf(e, "origin %s cycle failed; the next one runs as scheduled", what);
      } else {
        warn("cycle:" + what, String.valueOf(e), "Origin " + what + " cycle failed: " + e);
        LOG.debugf(e, "origin %s cycle failed", what);
      }
    }
  }

  /**
   * {@code git fetch --prune origin} in the base clone and every submodule. Package-private so a
   * test drives it off the scheduler. Answers how many repositories failed to fetch.
   */
  int fetchAll() {
    List<Target> targets = new ArrayList<>();
    for (AgentWorktrees.Repo repo : worktrees.repositories()) {
      targets.add(target(repo));
    }
    for (String agentId : worktrees.agentIds()) {
      targets.addAll(agentLocal(agentId));
    }
    int failures = 0;
    for (Target target : targets) {
      List<String> tampered = GitConfigGuard.violations(target.dir(), target.origins());
      if (!tampered.isEmpty()) {
        failures++;
        warn(
            "fetch:" + target.where(),
            tampered.toString(),
            "Not fetching " + target.where() + ": its config carries " + tampered);
        continue;
      }
      cleared("fetch:" + target.where());
      GitExec.Out fetched =
          GitExec.network(
              target.dir(),
              GitExec.workspaceCredential(),
              gitTimeout,
              "fetch",
              "--prune",
              "--quiet",
              "origin",
              "+refs/heads/*:refs/remotes/origin/*",
              AgentWorktrees.ORIGIN_TAGS_REFSPEC);
      if (fetched.ok()) {
        cleared("fetch-failed:" + target.where());
        if (standingAgent.get().isPresent() && isBaseRepoTarget(target)) {
          fastForwardIfCleanDefaultBranch(target);
        }
      } else {
        failures++;
        if (closed) {
          continue;
        }
        String message = redacted(fetched.message());
        warn(
            "fetch-failed:" + target.where(),
            message,
            "Fetching " + target.where() + " failed: " + message);
      }
    }
    return failures;
  }

  /**
   * One push cycle over every repository and every agent. Package-private so a test drives it off
   * the scheduler. Answers what it pushed, in order.
   */
  List<AgentBranchPushed> pushCycle() {
    List<AgentBranchPushed> pushed = new ArrayList<>();
    if (!autoPush) {
      return pushed;
    }
    Path agentsRoot = worktrees.agentsRoot().toAbsolutePath().normalize();
    Path baseParent = worktrees.base().toAbsolutePath().normalize().getParent();
    Path itemWorktreesRoot = baseParent == null ? null : baseParent.resolve("worktrees");
    Optional<String> standingId = standingAgent.get();
    List<AgentWorktrees.Repo> repos = worktrees.repositories();
    for (AgentWorktrees.Repo repo : repos) {
      Path repository = worktrees.dirOf(repo);
      for (Worktree worktree : list(repository)) {
        Path path = worktree.path().toAbsolutePath().normalize();
        if (worktree.branch() == null || worktree.branch().equals(repo.defaultBranch())) {
          continue;
        }
        if (path.startsWith(agentsRoot) && !path.equals(agentsRoot)) {
          String agentId = agentsRoot.relativize(path).getName(0).toString();
          // Only the worktree the daemon made for this agent counts. Agents share the OS user, so one
          // could add a worktree of its own under another agent's directory; its branch must never be
          // pushed with that other agent's credential.
          if (!AgentWorktrees.validAgentId(agentId)
              || !worktrees.contained(agentId)
              || !path.equals(expectedWorktree(agentId, repo))) {
            continue;
          }
          report(pushIfNew(target(repo), agentId, worktree.branch(), worktree.head()), pushed);
        } else if (standingId.isPresent()
            && itemWorktreesRoot != null
            && path.startsWith(itemWorktreesRoot)
            && !path.equals(itemWorktreesRoot)
            && itemWorktreesRoot.relativize(path).getNameCount() == 2
            && !Files.isSymbolicLink(path)) {
          // A standing agent's item worktree created by `qits worktree take <qid>` (qits-4213).
          report(
              pushIfNew(target(repo), standingId.get(), worktree.branch(), worktree.head()),
              pushed);
        }
      }
    }
    String wrapperDefault = repos.get(0).defaultBranch();
    for (String agentId : worktrees.agentIds()) {
      for (Target local : agentLocal(agentId)) {
        // Read in the checkout itself: it is no worktree of anything in the base clone.
        GitExec.Out branch = GitExec.git(local.dir(), "symbolic-ref", "--quiet", "--short", "HEAD");
        GitExec.Out head = GitExec.git(local.dir(), "rev-parse", "--verify", "--quiet", "HEAD");
        if (!branch.ok()
            || !head.ok()
            || branch.line().isEmpty()
            || branch.line().equals(wrapperDefault)
            || branch.line().equals(AgentWorktrees.defaultBranch(local.dir()))) {
          continue;
        }
        report(pushIfNew(local, agentId, branch.line(), head.line()), pushed);
      }
    }
    return pushed;
  }

  private void report(AgentBranchPushed done, List<AgentBranchPushed> pushed) {
    if (done != null) {
      pushed.add(done);
      emit.accept(done);
    }
  }

  private AgentBranchPushed pushIfNew(Target target, String agentId, String branch, String head) {
    String key = agentId + '\u0000' + target.path() + '\u0000' + branch;
    if (head.equals(handled.get(key))) {
      return null;
    }
    Failing failed = failing.get(key);
    if (failed != null && failed.head().equals(head) && clock.getAsLong() < failed.retryAtMs()) {
      return null;
    }
    // A commit a release tag holds is delivered, even after the release deleted its branch: pushing
    // it again would bring the released branch back (qits-1688).
    GitExec.Out ahead = GitExec.git(target.dir(), AgentWorktrees.notOnOrigin(head));
    if (ahead.ok() && "0".equals(ahead.line())) {
      handled.put(key, head);
      return null;
    }
    String token =
        agentEnvironment.apply(agentId).map(env -> env.get(AGENT_CREDENTIAL)).orElse(null);
    if (token == null || token.isBlank()) {
      // Not handled: the branch is pushed once the host starts the agent again with its credential.
      // Never with the workspace's, and never with another agent's.
      LOG.debugf("not pushing %s for agent %s: its credential is not known", branch, agentId);
      return null;
    }
    List<String> tampered = GitConfigGuard.violations(target.dir(), target.origins());
    if (!tampered.isEmpty()) {
      warn(
          "push:" + target.where(),
          tampered.toString(),
          "Not pushing in " + target.where() + ": its config carries " + tampered);
      return null;
    }
    cleared("push:" + target.where());
    Pushed result = push(target.dir(), Map.of(AGENT_CREDENTIAL, token), branch);
    if (closed) {
      // Interrupted by close(): nothing to learn from it, and nothing to warn about.
      return null;
    }
    String subject = "push-failed:" + agentId + ":" + target.where() + ":" + branch;
    switch (result.outcome()) {
      case PUSHED, DIVERGED -> {
        handled.put(key, head);
        failing.remove(key);
        cleared(subject);
      }
      case FAILED, RETRY_LATER -> {
        int failures = failed != null && failed.head().equals(head) ? failed.failures() + 1 : 1;
        long backoff = backoff(failures);
        failing.put(key, new Failing(head, failures, clock.getAsLong() + backoff));
        warn(
            subject,
            result.outcome() + " " + result.message(),
            String.format(
                "Pushing %s in %s for agent %s failed (%s, %d in a row; next try in %d s): %s",
                branch,
                target.where(),
                agentId,
                result.outcome() == PushOutcome.FAILED ? "refused" : "transient",
                failures,
                TimeUnit.MILLISECONDS.toSeconds(backoff),
                result.message()));
      }
    }
    return result.outcome() == PushOutcome.PUSHED
        ? new AgentBranchPushed(agentId, target.name(), branch, head)
        : null;
  }

  /** The wait after the {@code failures}th failure in a row of one head. */
  private static long backoff(int failures) {
    long wait = FAILURE_BACKOFF_INITIAL_MS;
    for (int i = 1; i < failures && wait < FAILURE_BACKOFF_MAX_MS; i++) {
      wait *= 2;
    }
    return Math.min(FAILURE_BACKOFF_MAX_MS, wait);
  }

  private Target target(AgentWorktrees.Repo repo) {
    String url = repo.originUrl();
    return new Target(
        worktrees.dirOf(repo),
        repo.path(),
        repo.name(),
        url,
        url == null ? null : List.of(url),
        where(repo));
  }

  /**
   * The agent's agent-local repositories (qits-1886): every submodule its wrapper worktree's {@code
   * .gitmodules} declares that the base clone does not have and that holds a checkout, then the
   * same one level down inside each one accepted, a parent before its children. Read from {@code
   * .gitmodules} rather than {@code submodule status --recursive}, which would walk every base
   * submodule of every agent each cycle to find the rare one that is new.
   *
   * <p>A path the base clone has is walked too (qits-2166): when no worktree of it was made for
   * this agent, the agent's own {@code update --init} clones it there, into this agent's {@code
   * modules/}. The worktree that was made — its git dir under the base clone's own {@code modules/}
   * — or a checkout pointing anywhere else is passed over without a word, being the base loop's or
   * nobody's.
   *
   * <p>Agents share the OS user, so each checkout is held to what {@link #expectedWorktree} and
   * {@link AgentWorktrees#contained} give a base repository: its path, real-path resolved, is
   * exactly its place in this agent's wrapper worktree (no link out), and its git dir lies under
   * this agent's wrapper worktree git dir's {@code modules/} — where git put it, and where no other
   * agent's submodule command would. A clone planted at a declared path, or a {@code .git} file
   * pointing into another agent's modules, is not this agent's and is skipped. The origin it is
   * held to ({@link GitConfigGuard}) is its {@code .gitmodules} url resolved against the parent's —
   * the wrapper's recorded origin, or the parent agent-local repository's expected one — never its
   * own {@code remote.origin.url}. That url without a trailing {@code .git} is accepted as well
   * (qits-2166): the base clone's boot writes {@code submodule.<name>.url} in that form ({@link
   * Provisioner#siblingUrl}) into the config every worktree shares, so an agent's own {@code update
   * --init} clones from it. Both are derived here; neither is read from any config.
   */
  private List<Target> agentLocal(String agentId) {
    List<Target> found = new ArrayList<>();
    if (!AgentWorktrees.validAgentId(agentId) || !worktrees.exists(agentId)) {
      return found;
    }
    List<AgentWorktrees.Repo> repos = worktrees.repositories();
    String wrapperUrl = repos.get(0).originUrl();
    Path wrapper;
    Path modules;
    try {
      wrapper = worktrees.wrapperDir(agentId).toRealPath();
      Path gitDir = realGitDir(wrapper);
      if (wrapperUrl == null
          || gitDir == null
          || !gitDir.getParent().equals(worktrees.base().resolve(".git/worktrees").toRealPath())) {
        return found;
      }
      modules = gitDir.resolve("modules");
    } catch (IOException e) {
      return found;
    }
    Set<String> basePaths = new HashSet<>();
    repos.forEach(repo -> basePaths.add(repo.path()));
    walk(agentId, wrapper, modules, basePaths, "", wrapperUrl, 0, found);
    return found;
  }

  private void walk(
      String agentId,
      Path wrapper,
      Path modules,
      Set<String> basePaths,
      String parent,
      String parentUrl,
      int depth,
      List<Target> found) {
    if (depth >= Provisioner.MAX_SUBMODULE_DEPTH) {
      return;
    }
    Path parentDir = parent.isEmpty() ? wrapper : wrapper.resolve(parent);
    String gitmodules = parentDir.resolve(".gitmodules").toString();
    GitExec.Out listed =
        GitExec.git(
            wrapper, "config", "--file", gitmodules, "--get-regexp", "^submodule\\..*\\.path$");
    if (!listed.ok()) {
      return;
    }
    List<Target> accepted = new ArrayList<>();
    for (Provisioner.Submodule sub : Provisioner.parseSubmodules(listed.stdout())) {
      // The path and the url come from a file the agent writes: confined, and resolved here.
      if (!AgentWorktrees.confined(sub.path())) {
        continue;
      }
      String path = parent.isEmpty() ? sub.path() : parent + "/" + sub.path();
      Path dir = wrapper.resolve(path);
      if (!Files.exists(dir.resolve(".git"), LinkOption.NOFOLLOW_LINKS)
          || (basePaths.contains(path) && (inBaseModules(dir) || !gitDirUnder(dir, modules)))) {
        // A base path whose checkout git did not make for this agent is the worktree the daemon
        // made (pushed by the base loop), or not this agent's at all: no warning either way.
        continue;
      }
      String where = path + " (agent " + agentId + ")";
      GitExec.Out url =
          GitExec.git(wrapper, "config", "--file", gitmodules, "submodule." + sub.name() + ".url");
      String expected = url.ok() ? Provisioner.resolveSubmoduleUrl(url.line(), parentUrl) : null;
      if (expected == null) {
        warn(
            "local:" + where,
            "unresolvable",
            "Not syncing " + where + ": its .gitmodules url is unresolvable");
        continue;
      }
      if (!ownCheckout(dir, wrapper.resolve(path), modules)) {
        warn(
            "local:" + where,
            "not its own",
            "Not syncing " + where + ": its checkout is not where this agent's git put it");
        continue;
      }
      cleared("local:" + where);
      accepted.add(
          new Target(
              dir,
              path,
              Provisioner.basename(expected),
              expected,
              acceptedOrigins(expected),
              where));
    }
    for (Target target : accepted) {
      found.add(target);
      walk(
          agentId,
          wrapper,
          modules,
          basePaths,
          target.path(),
          target.originUrl(),
          depth + 1,
          found);
    }
  }

  /**
   * The origins an agent-local checkout may carry: {@code expected}, and the same without a
   * trailing {@code .git} — the form {@link Provisioner#siblingUrl} writes into the shared config
   * (qits-2166).
   */
  private static List<String> acceptedOrigins(String expected) {
    return expected.endsWith(".git") && expected.length() > ".git".length()
        ? List.of(expected, expected.substring(0, expected.length() - ".git".length()))
        : List.of(expected);
  }

  /**
   * Whether {@code dir} is a checkout this agent's git made: its real path is {@code expected}, and
   * its real git dir lies under {@code modules}.
   */
  private static boolean ownCheckout(Path dir, Path expected, Path modules) {
    try {
      return dir.toRealPath().equals(expected) && gitDirUnder(dir, modules);
    } catch (IOException e) {
      return false;
    }
  }

  /**
   * Whether {@code dir/.git} is a file whose {@code gitdir:} line, resolved lexically, lies under
   * the base clone's {@code .git/modules} — the worktree the daemon made. Read without spawning
   * git, so the walk costs no process per ordinary submodule; it only ever rules a checkout out.
   */
  private boolean inBaseModules(Path dir) {
    Path dotGit = dir.resolve(".git");
    if (!Files.isRegularFile(dotGit, LinkOption.NOFOLLOW_LINKS)) {
      return false;
    }
    try (java.io.BufferedReader reader = Files.newBufferedReader(dotGit)) {
      String first = reader.readLine();
      if (first == null || !first.startsWith("gitdir:")) {
        return false;
      }
      Path gitDir = dir.resolve(first.substring("gitdir:".length()).strip()).normalize();
      Path baseModules = worktrees.base().resolve(".git/modules").toAbsolutePath().normalize();
      return gitDir.startsWith(baseModules)
          || (Files.isDirectory(baseModules) && gitDir.startsWith(baseModules.toRealPath()));
    } catch (IOException | RuntimeException e) {
      return false;
    }
  }

  /** Whether {@code dir}'s real git dir lies strictly under {@code modules}. */
  private static boolean gitDirUnder(Path dir, Path modules) {
    try {
      Path gitDir = realGitDir(dir);
      return gitDir != null && gitDir.startsWith(modules) && !gitDir.equals(modules);
    } catch (IOException e) {
      return false;
    }
  }

  /** {@code rev-parse --absolute-git-dir} in {@code dir}, real-path resolved; null if git fails. */
  private static Path realGitDir(Path dir) throws IOException {
    GitExec.Out gitDir = GitExec.git(dir, "rev-parse", "--absolute-git-dir");
    return gitDir.ok() && !gitDir.line().isEmpty() ? Path.of(gitDir.line()).toRealPath() : null;
  }

  /** What one push came to, and git's last word on it (credential-free, for a log). */
  record Pushed(PushOutcome outcome, String message) {}

  /** Push one branch with retry. Package-private so a test can drive the classification. */
  Pushed push(Path repository, Map<String, String> credential, String branch) {
    long backoff = backoffInitialMs;
    String refspec = "refs/heads/" + branch + ":refs/heads/" + branch;
    String message = "not attempted: the origin sync is closing";
    for (int attempt = 1; attempt <= maxAttempts && !closed; attempt++) {
      GitExec.Out result =
          GitExec.network(repository, credential, gitTimeout, "push", "origin", refspec);
      if (result.ok()) {
        return new Pushed(PushOutcome.PUSHED, "");
      }
      message = redacted(result.message());
      if (result.timedOut()) {
        // A stall is no lock: another attempt would hold every other push for one more deadline.
        return new Pushed(PushOutcome.RETRY_LATER, message);
      }
      switch (classify(result.message())) {
        case NON_FAST_FORWARD -> {
          LOG.infof("not pushing %s: the git host has commits it lacks (%s)", branch, message);
          return new Pushed(PushOutcome.DIVERGED, message);
        }
        case FATAL -> {
          return new Pushed(PushOutcome.FAILED, message);
        }
        case TRANSIENT -> {
          if (attempt < maxAttempts) {
            sleep(backoff);
            backoff = Math.min(backoffMaxMs, backoff * 2);
          }
        }
      }
    }
    return new Pushed(PushOutcome.RETRY_LATER, message);
  }

  /**
   * {@code message} with any user-info in a url masked. The daemon's origins carry none — the
   * credential travels in the environment — but a message is logged, and a url an agent's config
   * could have smuggled in must not put a secret there.
   */
  static String redacted(String message) {
    return message == null ? "" : message.replaceAll("://[^/@\\s]+@", "://***@");
  }

  /** Every worktree of {@code repository}. */
  static List<Worktree> list(Path repository) {
    GitExec.Out out = GitExec.git(repository, "worktree", "list", "--porcelain");
    List<Worktree> worktrees = new ArrayList<>();
    if (!out.ok()) {
      return worktrees;
    }
    String path = null;
    String head = "";
    String branch = null;
    for (String line : (out.stdout() + "\n").split("\n", -1)) {
      if (line.isEmpty()) {
        if (path != null) {
          worktrees.add(new Worktree(Path.of(path), head, branch));
        }
        path = null;
        head = "";
        branch = null;
      } else if (line.startsWith("worktree ")) {
        path = line.substring("worktree ".length());
      } else if (line.startsWith("HEAD ")) {
        head = line.substring("HEAD ".length());
      } else if (line.startsWith("branch refs/heads/")) {
        branch = line.substring("branch refs/heads/".length());
      }
    }
    return worktrees;
  }

  private static Rejection classify(String output) {
    String o = output == null ? "" : output.toLowerCase(Locale.ROOT);
    if (o.contains("fetch first") || o.contains("non-fast-forward") || o.contains("[rejected]")) {
      return Rejection.NON_FAST_FORWARD;
    }
    if (o.contains("cannot lock ref")
        || o.contains("failed to lock")
        || o.contains("unable to create")
        || o.contains("index.lock")
        || o.contains("could not read from remote")
        || o.contains("hung up")
        || o.contains("connection")
        || o.contains("timed out")) {
      return Rejection.TRANSIENT;
    }
    return Rejection.FATAL;
  }

  private void sleep(long ms) {
    if (ms <= 0) {
      return;
    }
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private boolean isBaseRepoTarget(Target target) {
    Path base = worktrees.base().toAbsolutePath().normalize();
    Path dir = target.dir().toAbsolutePath().normalize();
    return dir.equals(base) || dir.startsWith(base);
  }

  private void fastForwardIfCleanDefaultBranch(Target target) {
    String defaultBranch = AgentWorktrees.defaultBranch(target.dir());
    if (defaultBranch == null || defaultBranch.isBlank()) {
      return;
    }
    GitExec.Out branch = GitExec.git(target.dir(), "symbolic-ref", "--quiet", "--short", "HEAD");
    if (!branch.ok() || !defaultBranch.equals(branch.line())) {
      return;
    }
    GitExec.Out status =
        GitExec.git(
            target.dir(), "status", "--porcelain", "--untracked-files=no", "--ignore-submodules=all");
    if (!status.ok() || !status.stdout().isBlank()) {
      return;
    }
    GitExec.Out merged =
        GitExec.git(target.dir(), "merge", "--ff-only", "--quiet", "origin/" + defaultBranch);
    if (!merged.ok()) {
      LOG.debugf(
          "could not fast-forward %s to origin/%s: %s",
          target.where(), defaultBranch, merged.message());
    }
  }

  private Path expectedWorktree(String agentId, AgentWorktrees.Repo repo) {
    Path wrapper = worktrees.wrapperDir(agentId).toAbsolutePath().normalize();
    return repo.wrapper() ? wrapper : wrapper.resolve(repo.path()).normalize();
  }

  private static String where(AgentWorktrees.Repo repo) {
    return repo.path().isEmpty() ? "the wrapper" : repo.path();
  }

  /**
   * WARN {@code message} about {@code subject}: the first time, whenever {@code fingerprint} — what
   * is wrong, without what changes from one cycle to the next — changes, and otherwise at most
   * every {@link #WARN_INTERVAL_MS} while it lasts. Once a refusal stopped a repository's sync for
   * the daemon's whole life on a single line (qits-2365); one line a cycle would bury everything
   * else.
   */
  private void warn(String subject, String fingerprint, String message) {
    long now = clock.getAsLong();
    Warning[] logged = new Warning[1];
    warnings.compute(
        subject,
        (s, last) -> {
          if (last != null
              && last.fingerprint().equals(fingerprint)
              && now - last.atMs() < WARN_INTERVAL_MS) {
            return last;
          }
          logged[0] = new Warning(fingerprint, now, last == null ? 1 : last.count() + 1);
          return logged[0];
        });
    if (logged[0] != null) {
      warned.add(subject);
      LOG.warn(message);
    }
  }

  /** {@code subject}'s condition is over: its next occurrence warns at once. */
  private void cleared(String subject) {
    warnings.remove(subject);
  }

  /**
   * How many WARNs {@code subject} has had since its condition last cleared. Package-private so a
   * test can assert on the rate limit.
   */
  int warnings(String subject) {
    Warning last = warnings.get(subject);
    return last == null ? 0 : last.count();
  }

  /** Every subject ever warned about. Package-private so a test can assert nothing was. */
  final Set<String> warned = ConcurrentHashMap.newKeySet();

  void close() {
    closed = true;
    fetchScheduler.shutdownNow();
    pushScheduler.shutdownNow();
  }
}
