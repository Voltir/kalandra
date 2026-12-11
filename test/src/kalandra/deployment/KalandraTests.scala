package kalandra.deployment

import java.nio.file.Path

import grit.commands.caller.Callers
import grit.core.agent.Subagent
import grit.core.host.{Allowlist, Argv, MachineName, RelPath, Sources}
import grit.core.id.{AgentType, EdgeName, Sha256}
import grit.core.identity.Account
import grit.core.message.Tokens
import grit.core.model.{Effort, ModelId, ModelRef, Upstream}
import grit.core.place.{Directory, Place}
import grit.core.spend.DailyCap
import grit.core.tool.ToolName
import grit.core.visibility.{Integrity, Label, Labelled, Party, Room}
import grit.edge.http.Listen
import grit.kit.deployment.{Assembly, DeploymentVersion, Offered, Placer, RepositoryClone}

import kalandra.edge.{Mount, OwnCommands}
import kalandra.main.Main
import utest.*

object KalandraTests extends TestSuite {

  /** Where a deployment built in a test listens: serve's default address. */
  val Listening: Listen = Listen.parse("127.0.0.1:7317").fold(sys.error, identity)

  /** The machines a deployment built in a test runs on: serve on `engine-box`, grit's coders on
    * `coder-box`.
    */
  val Machines: KalandraMachines = KalandraMachines
    .read(
      Map(
        Mount.EngineMachineVar -> "engine-box",
        KalandraMachines.GritMachineVar -> "coder-box"
      )
    )
    .fold(sys.error, identity)

  /** Who a deployment built in a test takes requests from: the owner on [[Machines]]' engine, by
    * two throwaway digests.
    */
  val Calling: Callers = Mount
    .callers(
      Kalandra.Owner,
      Machines.engine,
      Map(
        Mount.OwnerDigestVar -> Sha256.text("o" * 43).hex,
        Mount.SessionsDigestVar -> Sha256.text("s" * 43).hex
      )
    )
    .fold(sys.error, identity)

  private val checkout: Directory =
    Directory.of("/home/someone/grit").fold(sys.error, identity)

  /** kalandra's own checkout in a test. */
  val Own: Directory = Directory.of("/home/someone/kalandra").fold(sys.error, identity)

  /** grit's clone on the laptop in a test, as kalandra reads it there with no variable set. */
  val Grit: RepositoryClone = Main.grit(Map("HOME" -> "/home/laptop"))
  val OwnClone: RepositoryClone =
    Kalandra.clone(Kalandra.KalandraRepository, Path.of("/c"), Path.of("/c/.claude/worktrees"))

  private lazy val kalandra =
    Kalandra.deployment(checkout, Own, Grit, Machines, Listening, Calling).fold(sys.error, identity)

  private def direct(model: String): ModelRef =
    ModelRef(ModelId.of(model).getOrElse(sys.error(model)), Some(Upstream.AnthropicApi))

  private val evidence: Directory =
    Directory.of("/home/someone/.cache/grit-propose").fold(sys.error, identity)

  private lazy val proposer = Kalandra.proposing(checkout, evidence).fold(sys.error, identity)

  val tests = Tests {
    test(
      "a proposer's turns are offered the coding tools' reads and project_propose alone"
    ) {
      (
        proposer.offer.tools,
        proposer.plugins
          .flatMap(_.commands)
          .filter(_.offeredToTurns)
          .map(c => ToolName.value(c.spec.name))
      ) ==> (Offered.Read, Vector("project_propose"))
    }

    test(
      "a proposer's evidence checkouts, under its evidence root, are rooms at kalandra's label, as the checkout is"
    ) {
      val checkout0 =
        Place.read("fs:/home/someone/.cache/grit-propose/propose-1").fold(sys.error, identity)
      val rooms = proposer.visibility.rooms
      (
        rooms.label(Room(checkout0, None)),
        rooms.label(Room(Kalandra.room(checkout), None)),
        rooms.label(Room(Place.read("fs:/home/someone").fold(sys.error, identity), None))
      ) ==> (
        Labelled.Mapped(Kalandra.Kept),
        Labelled.Mapped(Kalandra.Kept),
        Labelled.Unmapped(Label.Public)
      )
    }

    test(
      "a proposer runs on Claude Opus 5.5 at 8,192 tokens a reply, 20 calls a turn over a 32,000-token window, 3 turns a proposal, under the version proposer, a day at most $6"
    ) {
      (
        proposer.policy.turn.rungs.map(r => (r.assignment.ref, r.assignment.maxTokens)),
        (proposer.offer.rounds.calls, proposer.offer.rounds.limit, proposer.assembly),
        Kalandra.ProposerTurns,
        DeploymentVersion.value(proposer.version),
        proposer.budget.cap,
        proposer.placer
      ) ==> (
        Vector((direct("anthropic/claude-opus-5-5"), 8_192)),
        (20, None, Assembly.Linear(Tokens(32_000))),
        3,
        "proposer",
        DailyCap.of("6").toOption,
        Kalandra.ProposerPlacer
      )
    }

    test("serve's one edge is grit's commands edge, needing no variable") {
      kalandra.edges.map(e => (EdgeName.value(e.name), e.needs)) ==> Vector(("commands", Vector()))
    }

    test(
      "grit's machine hosts grit from its clone in Projects/grit, its copies under .local/share/grit/copies/grit, and serve hosts kalandra's own, its worktrees under .claude/worktrees"
    ) {
      def on(m: MachineName) =
        kalandra
          .hostedOn(m)
          .map(h => (h.cloned.repository.name, h.cloned.at.toString, h.cloned.copies.toString))
      (on(Machines.grit), on(Machines.engine)) ==> (
        Vector(
          ("grit", "/home/laptop/Projects/grit", "/home/laptop/.local/share/grit/copies/grit")
        ),
        Vector(("kalandra", "/home/someone/kalandra", "/home/someone/kalandra/.claude/worktrees"))
      )
    }

    test("the laptop's clone of grit is where KALANDRA_GRIT_CLONE and KALANDRA_GRIT_COPIES say") {
      val named = Main.grit(
        Map(
          "HOME" -> "/home/laptop",
          "KALANDRA_GRIT_CLONE" -> "/src/grit",
          "KALANDRA_GRIT_COPIES" -> "/var/copies"
        )
      )
      (named.at.toString, named.copies.toString) ==> ("/src/grit", "/var/copies")
    }

    test(
      "a conversation in grit's repository runs on grit's machine, two runs at a time, and every other on serve's machine"
    ) {
      (
        kalandra.machines.of(Kalandra.GritRepository.place),
        kalandra.machines.of(Kalandra.KalandraRepository.place),
        kalandra.machines.of(Kalandra.room(checkout)),
        kalandra.machines.runs
      ) ==> (Machines.grit, Machines.engine, Machines.engine, Map(Machines.grit -> 2))
    }

    test(
      "a turn may start grit's coder on DeepSeek flash at DeepSeek's API with 65,536 tokens a reply, kalandra's on GLM 5.3 flash at z-ai/fp8 with 8,192, each at medium effort, and a specialist on Claude Haiku 5.5"
    ) {
      kalandra.subagents.byType.values.toVector
        .sortBy(s => AgentType.value(s.agent))
        .map(s =>
          (
            AgentType.value(s.agent),
            s.ladder.rungs
              .map(r => (r.assignment.ref.toString, r.assignment.maxTokens, r.assignment.effort)),
            s.spendCap.toString,
            s.requires
          )
        ) ==> Vector(
        (
          "grit-coder",
          Vector(("deepseek/deepseek-flash @ api.deepseek.com", 65_536, Some(Effort.Medium))),
          "SpendCap(0.50)",
          Integrity.WritesOut
        ),
        (
          "kalandra-coder",
          Vector(("z-ai/glm-5.3-flash @ z-ai/fp8", 8_192, Some(Effort.Medium))),
          "SpendCap(0.15)",
          Integrity.WritesOut
        ),
        (
          "specialist",
          Vector(("anthropic/claude-haiku-5-5 @ api.anthropic.com", 2_048, None)),
          "SpendCap(0.02)",
          Integrity.Member
        )
      )
    }

    test("a coder's turn makes at most 512 model calls; the specialist's, the deployment's") {
      kalandra.subagents.byType.values.toVector
        .sortBy(s => AgentType.value(s.agent))
        .map(s =>
          (
            AgentType.value(s.agent),
            s.calls match {
              case Subagent.CallLimit.AtMost(calls) => Some(calls)
              case Subagent.CallLimit.Deployments => None
            }
          )
        ) ==> Vector(("grit-coder", Some(512)), ("kalandra-coder", Some(512)), ("specialist", None))
    }

    test(
      "a repository's files are labelled internal, as the checkout's room is, and believed at most at member's integrity"
    ) {
      Kalandra.Repositories.map(r =>
        (
          kalandra.visibility.rooms.label(Room(r.place, None)),
          kalandra.visibility.capOf(r.place)
        )
      ) ==> Vector.fill(2)((Labelled.Mapped(Kalandra.Kept), Some(Integrity.Member)))
    }

    test("a coder runs git add, git commit and a build, never git config or a push") {
      def argv(words: String*) = Argv.of(words.head, words.tail*).fold(sys.error, identity)
      val grit = Kalandra.allowlist(Kalandra.GritRepository)
      val own = Kalandra.allowlist(Kalandra.KalandraRepository)
      (
        Vector(
          argv("git", "add", "src"),
          argv("git", "commit", "-m", "x"),
          argv("./mill", "kalandra.compile"),
          argv("scripts/check", "grit.core.agenda.AgendaTests")
        ).map(grit.permits),
        Vector(argv("git", "config", "user.name", "x"), argv("git", "push"), argv("scripts/check"))
          .map(grit.permits),
        own.permits(argv("scripts/check", "x"))
      ) ==> (Vector(true, true, true, true), Vector(false, false, false), false)
    }

    test("a coder's builds are cleared, so they start without the guard's model; git is not") {
      def argv(program: String) = Argv.of(program).fold(sys.error, identity)
      def built(a: Allowlist) = a.cleared.collect { case Allowlist.Rule.Following(b, _) => b }
      val grit = Kalandra.allowlist(Kalandra.GritRepository)
      val own = Kalandra.allowlist(Kalandra.KalandraRepository)
      (built(grit).take(2), built(own)) ==>
        (Vector(argv("./mill"), argv("scripts/check")), Vector(argv("./mill")))
    }

    test("a grit coder runs scout's queries, cleared, but not its server; a kalandra coder none") {
      def argv(words: String*) = Argv.of(words.head, words.tail*).fold(sys.error, identity)
      val grit = Kalandra.allowlist(Kalandra.GritRepository)
      val own = Kalandra.allowlist(Kalandra.KalandraRepository)
      val queries = Vector("show", "tests", "file", "uses", "find", "surface")
      val scout = grit.cleared.collect {
        case Allowlist.Rule.Following(a, _) if a.program == "scripts/scout" => a.args.mkString(" ")
      }
      (
        scout,
        grit.permits(argv("scripts/scout", "show", "Moves.ask")),
        grit.permits(argv("scripts/scout", "mcp")),
        grit.permits(argv("scripts/scout", "show")),
        own.permits(argv("scripts/scout", "show", "Moves.ask"))
      ) ==> (queries, true, false, false, false)
    }

    test("the laptop's grit clone names scout as what reads its Scala; kalandra's names nothing") {
      (
        Grit.sources.map(_.line(Sources.Read.Searching)),
        OwnClone.sources
      ) ==> (
        Some(
          s"${Sources.Lead}`scripts/scout uses` for every use of a definition, or " +
            "`scripts/scout find` for a definition by part of its name."
        ),
        None
      )
    }

    test(
      "the laptop's grit clone stops its copies' builds by a shutdown grit's allowlist clears; kalandra's by none"
    ) {
      val shutdown = Grit.shutdown
      (
        shutdown.map(s => (s.command.written, s.ifPresent.map(RelPath.value))),
        shutdown.exists(s =>
          Kalandra.allowlist(Kalandra.GritRepository).cleared.exists(_.permits(s.command))
        ),
        OwnClone.shutdown
      ) ==> (Some(("./mill shutdown", Some("out/mill-daemon"))), true, None)
    }

    test("a proposer declares no schedules, no jobs and no edge") {
      (proposer.schedules.size, proposer.jobs.size, proposer.edges.size) ==> (0, 0, 0)
    }

    test(
      "the checkout's room is declared internal, so a command there reads internal rows"
    ) {
      // Tx.writable reads a room's label only where the labeller maps it explicitly; anywhere
      // else a command's transaction reads public rows alone.
      val room = Room(Kalandra.room(checkout), None)
      val rooms = Kalandra.rooms(checkout).fold(sys.error, identity)
      (rooms.declares(room), rooms.label(room)) ==> (
        true,
        Labelled.Mapped(Kalandra.Kept)
      )
      val elsewhere =
        Room(Place.read("fs:/tmp").fold(sys.error, identity), None)
      rooms.declares(elsewhere) ==> false
    }

    test(
      "the deployment labels its room as its rooms do, and its owner and whoever runs its chat here are cleared for it"
    ) {
      val visible = kalandra.visibility
      visible.rooms.label(Room(Kalandra.room(checkout), None)) ==> Labelled
        .Mapped(Kalandra.Kept)
      visible.grants.map(g =>
        (visible.groups.filter(_.name == g.group).map(_.accounts), g.label)
      ) ==>
        Vector((Vector(Set[Account](Kalandra.Owner, Account.Local)), Kalandra.Kept))
    }

    test(
      "turns run on Claude Sonnet 5.5 and every other role on Claude Haiku 5.5, each through Anthropic's API"
    ) {
      kalandra.policy.ladders.map(_.rungs.map(_.assignment.ref)) ==> Vector(
        Vector(direct("anthropic/claude-sonnet-5-5")),
        Vector(direct("anthropic/claude-haiku-5-5")),
        Vector(direct("anthropic/claude-haiku-5-5")),
        Vector(direct("anthropic/claude-haiku-5-5")),
        Vector(direct("anthropic/claude-haiku-5-5"))
      )
    }

    test(
      "both models and Jev are cleared for the room's label, so a turn in the room may call them"
    ) {
      val clearances = kalandra.visibility.clearances
      Vector(
        Party.of(direct("anthropic/claude-sonnet-5-5")),
        Party.of(direct("anthropic/claude-haiku-5-5")),
        Some(Party.Service(Placer.JevService))
      ).map(_.map(clearances.of)) ==> Vector.fill(3)(Some(Kalandra.Kept))
    }

    test(
      "Jev places each message, a day spends at most $1, and a window holds 32,000 tokens"
    ) {
      (kalandra.placer, kalandra.budget.cap, kalandra.assembly) ==> (
        Placer.Jev,
        DailyCap.of("1").toOption,
        Assembly.Linear(Tokens(32_000))
      )
    }

    test(
      "a turn makes at most 12 model calls, its input bounded by its pin, not by the deployment"
    ) {
      (kalandra.offer.rounds.calls, kalandra.offer.rounds.limit) ==> (12, None)
    }

    test("a turn is offered the plugin commands a session may run") {
      kalandra.plugins
        .flatMap(_.commands)
        .filter(_.offeredToTurns)
        .map(c => ToolName.value(c.spec.name))
        .toSet ==> Set(
        "project_new",
        "project_keep",
        "project_edit",
        "project_move",
        "project_reorder",
        "project_split",
        "project_show",
        "project_history",
        "project_list",
        "project_find",
        "project_export",
        "project_stale",
        "project_brief"
      )
    }

    test("no plugin command has the name of a command kalandra's edge adds") {
      val plugins = kalandra.plugins.flatMap(_.commands).map(c => ToolName.value(c.spec.name)).toSet
      OwnCommands.all.map(o => ToolName.value(o.name)).filter(plugins) ==> Vector()
    }

    test(
      "the one phrase ops/deploy.sh greps for an already-declared method is part of Projects.DeclaredAlready"
    ) {
      val greps = DeployScript.alreadyDeclaredGreps
      (greps.size, greps.forall(grit.projects.plugin.Projects.DeclaredAlready.contains)) ==> (
        1,
        true
      )
    }

    test(
      "the survey answer ops/deploy.sh reads as nothing left to re-key is Projects.NothingToRekey"
    ) {
      DeployScript.nothingToRekey ==> Some(grit.projects.plugin.Projects.NothingToRekey)
    }
  }
}

/** `ops/deploy.sh`'s text, read from the checkout the tests run in, for what it greps grit's reply for. */
object DeployScript {

  /** The text of `ops/deploy.sh`, found in the working directory or one of its parents. */
  lazy val text: String = Iterator
    .iterate(java.nio.file.Paths.get("").toAbsolutePath)(_.getParent)
    .takeWhile(_ != null)
    .map(_.resolve("ops/deploy.sh"))
    .find(java.nio.file.Files.exists(_))
    .map(java.nio.file.Files.readString(_))
    .getOrElse(sys.error("ops/deploy.sh not found above the working directory"))

  /** The answer the script reads as no project being left to re-key: its `rekey_none`. */
  def nothingToRekey: Option[String] =
    """(?m)^rekey_none="([^"]+)"$""".r.findFirstMatchIn(text).map(_.group(1))

  /** The phrases `== *"…"*` the script matches with, that name a declared method's reply. */
  def alreadyDeclaredGreps: Vector[String] =
    """== \*"([^"]+)"\*""".r
      .findAllMatchIn(text)
      .map(_.group(1))
      .filter(_.contains("declared already"))
      .toVector
}
