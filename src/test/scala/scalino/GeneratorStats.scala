package scalino

import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import scala.annotation.tailrec

/** What the program generator produces, to check that the properties test interesting programs.
  * Samples programs the way ScalaCheck does (sizes 0 to 100) and runs each on the interpreter
  * and the VM.
  *
  *   sbt "Test/runMain scalino.GeneratorStats [count]"
  */
object GeneratorStats:
  import Com.*

  def main(args: Array[String]): Unit =
    val count = args.headOption.flatMap(_.toIntOption).getOrElse(10000)
    val start = System.nanoTime()
    val samples = (0 until count).map: i =>
      val params = Gen.Parameters.default.withSize(i % 101)
      sample(Generators.program.pureApply(params, Seed(i.toLong)).com)
    val seconds = (System.nanoTime() - start) / 1e9

    println(f"$count programs generated and run in $seconds%.1f s\n")
    histogram("Outcome", samples.map(_.outcome))
    histogram("Loops in the program", samples.map(s => bucket(s.loops, 0, 1, 2, 3, 5, 10)))
    histogram("Deepest loop nesting", samples.map(_.nesting.toString))
    histogram("Size of the AST (nodes)", samples.map(s => bucket(s.nodes, 1, 10, 25, 50, 100, 200)))
    histogram("Instructions in C0(c)", samples.map(s => bucket(s.codeLength, 0, 10, 25, 50, 100, 200)))
    histogram("Steps of the VM", samples.map(s => bucket(s.steps, 0, 10, 50, 100, 500, 1000, 5000)))
    histogram("Values printed", samples.map(s => bucket(s.printed, 0, 1, 2, 5, 10, 20)))
    histogram("Largest value (bits)", samples.map(s => bucket(s.maxBits, 0, 4, 8, 16, 64, 256, 1024)))
    println(s"Largest value seen: ${samples.map(_.maxBits).max} bits, longest run: ${samples.map(_.steps).max} VM steps")

  final case class Sample(
      outcome: String, loops: Int, nesting: Int, nodes: Int,
      codeLength: Int, steps: Int, printed: Int, maxBits: Int,
  )

  def sample(c: Com): Sample =
    val code = Compiler.compile(c)
    val (steps, last) = countSteps(code)
    val outcome = Interpreter.run(c) match
      case Right(_)                                  => "terminates"
      case Left(Failure(Stuck.DivisionByZero, _))    => "stuck: division by zero"
      case Left(Failure(Stuck.Unbound(_), _))        => "stuck: unassigned variable"
      case Left(Failure(other, _))                   => s"stuck: $other"
    val values = last.store.values ++ last.out ++ last.stack
    Sample(outcome, loops(c), nesting(c), nodes(c), code.length, steps, last.out.length,
      values.map(_.bitLength).maxOption.getOrElse(0))

  /** Runs the machine and returns the number of steps and the last configuration reached. */
  def countSteps(code: Code): (Int, VM.Config) =
    @tailrec
    def loop(config: VM.Config, steps: Int): (Int, VM.Config) =
      if config.pc == code.length then (steps, config)
      else VM.step(code, config) match
        case Right(next) => loop(next, steps + 1)
        case Left(_)     => (steps, config)
    loop(VM.Config.initial, 0)

  def loops(c: Com): Int = c match
    case Sequence(c1, c2) => loops(c1) + loops(c2)
    case If(_, c1, c2)    => loops(c1) + loops(c2)
    case While(_, body)   => 1 + loops(body)
    case _                => 0

  def nesting(c: Com): Int = c match
    case Sequence(c1, c2) => nesting(c1) max nesting(c2)
    case If(_, c1, c2)    => nesting(c1) max nesting(c2)
    case While(_, body)   => 1 + nesting(body)
    case _                => 0

  def nodes(c: Com): Int = c match
    case Skip             => 1
    case Assign(_, a)     => 1 + nodes(a)
    case Print(a)         => 1 + nodes(a)
    case Sequence(c1, c2) => 1 + nodes(c1) + nodes(c2)
    case If(b, c1, c2)    => 1 + nodes(b) + nodes(c1) + nodes(c2)
    case While(b, body)   => 1 + nodes(b) + nodes(body)

  def nodes(a: AExp): Int = a match
    case AExp.Op(_, a1, a2) => 1 + nodes(a1) + nodes(a2)
    case AExp.Div(a1, a2)   => 1 + nodes(a1) + nodes(a2)
    case _                  => 1

  def nodes(b: BExp): Int = b match
    case BExp.Lt(a1, a2) => 1 + nodes(a1) + nodes(a2)
    case _               => 1

  /** The bucket of n among bounds b0 < b1 < …: "b_i–b_{i+1}−1", or "≥ b_last". */
  def bucket(n: Int, bounds: Int*): String =
    val label = bounds.zip(bounds.tail).collectFirst {
      case (lo, hi) if n < hi => if hi - lo == 1 then s"$lo" else s"$lo–${hi - 1}"
    }
    label.getOrElse(s"≥ ${bounds.last}")

  def histogram(title: String, labels: Seq[String]): Unit =
    val counts = labels.groupMapReduce(identity)(_ => 1)(_ + _)
    // keep the order in which buckets are listed: sort by the first number in the label
    val order = counts.keys.toSeq.sortBy(l => ("""\d+""".r.findFirstIn(l).map(_.toInt).getOrElse(-1), l))
    println(title)
    for label <- order do
      val share = counts(label).toDouble / labels.size
      println(f"  $label%-28s ${counts(label)}%6d  ${share * 100}%5.1f %%  ${"█" * (share * 50).round.toInt}")
    println()
