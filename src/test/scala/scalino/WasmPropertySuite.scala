package scalino

import java.io.{BufferedReader, BufferedWriter, InputStreamReader, OutputStreamWriter}
import java.nio.charset.StandardCharsets
import java.util.Base64
import scala.annotation.tailrec
import scala.util.Try
import org.scalacheck.Prop
import org.scalacheck.Prop.{forAll, propBoolean}

/**  AI-Generated Property-based tests for the WebAssembly backend, executed in V8 via a single
  * persistent Node.js worker process.
  */
class WasmPropertySuite extends munit.ScalaCheckSuite:
  import Generators.*

  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(1000)

  private enum WasmOutcome:
    case Ok(out: Out)
    case Trapped(out: Out)

  private lazy val nodeAvailable: Boolean =
    Try {
      val proc = new ProcessBuilder("node", "--version").start()
      proc.waitFor() == 0
    }.getOrElse(false)

  /** Single Node.js process kept alive across all 1000+ property checks so V8
    * validates and runs each compiled `.wasm` module in sub-millisecond time.
    */
  private final class NodeWasmRunner:
    private val script =
      """const readline = require('readline');
        |const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
        |rl.on('line', (line) => {
        |  const sep = line.indexOf(' ');
        |  const mode = line.slice(0, sep);
        |  const bytes = Buffer.from(line.slice(sep + 1), 'base64');
        |  if (!WebAssembly.validate(bytes)) {
        |    process.stdout.write('INVALID\n');
        |    return;
        |  }
        |  if (mode === 'V') {
        |    process.stdout.write('VALID\n');
        |    return;
        |  }
        |  const out = [];
        |  try {
        |    const mod = new WebAssembly.Module(bytes);
        |    const inst = new WebAssembly.Instance(mod, {
        |      env: { print: (n) => out.push(n.toString()) }
        |    });
        |    inst.exports.main();
        |    process.stdout.write('OK ' + out.join(',') + '\n');
        |  } catch (e) {
        |    if (e instanceof WebAssembly.RuntimeError) {
        |      process.stdout.write('TRAP ' + out.join(',') + '\n');
        |    } else {
        |      process.stdout.write('ERR ' + e.message + '\n');
        |    }
        |  }
        |});
        |""".stripMargin

    private val proc = new ProcessBuilder("node", "-e", script).start()
    private val in   = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream, StandardCharsets.UTF_8))
    private val out  = new BufferedReader(new InputStreamReader(proc.getInputStream, StandardCharsets.UTF_8))

    private def request(mode: Char, bytes: Array[Byte]): String = synchronized {
      in.write(s"$mode ${Base64.getEncoder.encodeToString(bytes)}\n")
      in.flush()
      Option(out.readLine()).getOrElse(fail("Node.js WASM worker terminated unexpectedly"))
    }

    def validate(bytes: Array[Byte]): Boolean =
      request('V', bytes) == "VALID"

    def run(bytes: Array[Byte]): WasmOutcome =
      val line = request('R', bytes)
      def parseOut(rest: String): Out =
        if rest.isEmpty then Vector.empty else rest.split(",").toVector.map(BigInt(_))
      if line.startsWith("OK ") then WasmOutcome.Ok(parseOut(line.drop(3)))
      else if line.startsWith("TRAP ") then WasmOutcome.Trapped(parseOut(line.drop(5)))
      else fail(s"unexpected WASM worker response: $line")

    def close(): Unit =
      Try(in.close())
      Try(out.close())
      proc.destroy()

  private var runnerOpt: Option[NodeWasmRunner] = None

  private def runner: NodeWasmRunner =
    assume(nodeAvailable, "node is required to execute WebAssembly property tests")
    runnerOpt match
      case Some(r) => r
      case None =>
        val r = new NodeWasmRunner
        runnerOpt = Some(r)
        r

  override def afterAll(): Unit =
    runnerOpt.foreach(_.close())
    runnerOpt = None
    super.afterAll()

  /** Checks whether every intermediate value pushed during execution fits in signed
    * 64-bit `i64` (and no `Long.MinValue / -1` overflow occurs), matching the
    * soundness precondition of [[WasmCompiler]].
    */
  private def isI64Safe(c: Com): Boolean =
    val code = Compiler.compile(c)
    @tailrec
    def loop(cfg: VM.Config): Boolean =
      if cfg.pc == code.length then true
      else
        val divOverflow = (code.lift(cfg.pc), cfg.stack) match
          case (Some(Instr.Div), n2 :: n1 :: _) => n2 == BigInt(-1) && n1 == BigInt(Long.MinValue)
          case _                                => false
        if divOverflow then false
        else
          VM.step(code, cfg) match
            case Left(_)     => true // stuck before any i64 overflow
            case Right(next) => next.stack.forall(_.isValidLong) && loop(next)

    loop(VM.Config.initial)

  /** Appends `print(x)` for every variable bound in `store` (in sorted order), so
    * running the probed program in WebAssembly checks both the printed output and
    * the final value of every variable in the store.
    */
  private def appendStoreProbe(c: Com, vars: Vector[String]): Com =
    vars.foldLeft(c)((acc, x) => Com.Sequence(acc, Com.Print(AExp.Var(x))))

  property("every generated program compiles to a valid WebAssembly binary module"):
    forAll(program) { case Program(c) =>
      val bytes = WasmCompiler.compile(c).fold(e => fail(s"WASM compile failed: $e"), identity)
      assert(runner.validate(bytes), s"WebAssembly.validate rejected module for: $c")
    }

  property("WASM agrees with the interpreter on i64-safe programs (output, final store, and / 0 traps)"):
    forAll(program) { case Program(c) =>
      val interp = Interpreter.run(c)
      val eligible = isI64Safe(c) && (interp match
        case Left(Failure(Stuck.Unbound(_), _)) => false // WASM locals are zero-initialized
        case _                                  => true
      )
      eligible ==> (interp match
        case Right(Interpreter.State(store, out)) =>
          val vars        = store.keys.toVector.sorted
          val probed      = appendStoreProbe(c, vars)
          val bytes       = WasmCompiler.compile(probed).fold(e => fail(s"WASM compile failed: $e"), identity)
          val expectedOut = out ++ vars.map(store)
          assertEquals(runner.run(bytes), WasmOutcome.Ok(expectedOut))
          Prop.proved
        case Left(Failure(Stuck.DivisionByZero, out)) =>
          val bytes = WasmCompiler.compile(c).fold(e => fail(s"WASM compile failed: $e"), identity)
          assertEquals(runner.run(bytes), WasmOutcome.Trapped(out))
          Prop.proved
        case Left(other) =>
          fail(s"unexpected interpreter failure: $other"),
      )
    }
