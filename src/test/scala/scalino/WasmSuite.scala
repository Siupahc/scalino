package scalino

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.collection.mutable
import scala.util.Try
import munit.Location

/** Tests for the WebAssembly backend (`.wasm` binary encoding, `.wat` text, and execution). */
class WasmSuite extends ScalinoSuite:

  private lazy val nodeAvailable: Boolean =
    Try {
      val proc = new ProcessBuilder("node", "--version").start()
      proc.waitFor() == 0
    }.getOrElse(false)

  private enum WasmResult:
    case Ok(out: Out)
    case Trapped(out: Out, message: String)

  /** Runs a compiled `.wasm` module in Node.js using V8's WebAssembly engine. */
  private def runWasm(program: Com)(using Location): WasmResult =
    assume(nodeAvailable, "node is required to execute WebAssembly modules")
    val bytes   = WasmCompiler.compile(program).orFail
    val tmpWasm = Files.createTempFile("scalino-test-", ".wasm")
    try
      Files.write(tmpWasm, bytes)
      val script =
        """const fs = require('fs');
          |const bytes = fs.readFileSync(process.argv[1]);
          |if (!WebAssembly.validate(bytes)) {
          |  console.error('INVALID_WASM');
          |  process.exit(3);
          |}
          |const mod = new WebAssembly.Module(bytes);
          |const inst = new WebAssembly.Instance(mod, {
          |  env: { print: (n) => console.log(n.toString()) }
          |});
          |try {
          |  inst.exports.main();
          |} catch (e) {
          |  if (e instanceof WebAssembly.RuntimeError) {
          |    console.error(e.message);
          |    process.exit(2);
          |  }
          |  throw e;
          |}
          |""".stripMargin
      val proc = new ProcessBuilder("node", "-e", script, tmpWasm.toAbsolutePath.toString).start()
      val stdout = new String(proc.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
      val stderr = new String(proc.getErrorStream.readAllBytes(), StandardCharsets.UTF_8)
      val code   = proc.waitFor()
      val printed =
        stdout.linesIterator.map(_.trim).filter(_.nonEmpty).map(BigInt(_)).toVector
      code match
        case 0 => WasmResult.Ok(printed)
        case 2 => WasmResult.Trapped(printed, stderr.trim)
        case other =>
          fail(s"node exited with $other\nstdout:\n$stdout\nstderr:\n$stderr")
    finally Files.deleteIfExists(tmpWasm)

  private def encodeU32(n: Int): Seq[Int] =
    val b = mutable.ArrayBuilder.make[Byte]
    WasmCompiler.writeU32(b, n)
    b.result().toSeq.map(_ & 0xFF)

  private def encodeS64(n: Long): Seq[Int] =
    val b = mutable.ArrayBuilder.make[Byte]
    WasmCompiler.writeS64(b, n)
    b.result().toSeq.map(_ & 0xFF)

  test("unsigned LEB128 encodes small and multi-byte values"):
    assertEquals(encodeU32(0), Seq(0x00))
    assertEquals(encodeU32(127), Seq(0x7F))
    assertEquals(encodeU32(128), Seq(0x80, 0x01))
    assertEquals(encodeU32(624485), Seq(0xE5, 0x8E, 0x26))

  test("signed LEB128 encodes boundaries including Long.MinValue and Long.MaxValue"):
    assertEquals(encodeS64(0L), Seq(0x00))
    assertEquals(encodeS64(63L), Seq(0x3F))
    assertEquals(encodeS64(64L), Seq(0xC0, 0x00))
    assertEquals(encodeS64(-1L), Seq(0x7F))
    assertEquals(encodeS64(-64L), Seq(0x40))
    assertEquals(encodeS64(-65L), Seq(0xBF, 0x7F))
    assertEquals(encodeS64(Long.MaxValue), Seq(0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x00))
    assertEquals(encodeS64(Long.MinValue), Seq(0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x7F))

  test("compiled .wasm starts with the WebAssembly magic header and version 1"):
    val bytes = WasmCompiler.compile(Com.Skip).orFail
    assertEquals(bytes.take(8).toSeq.map(_ & 0xFF), Seq(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))

  test("literals outside signed 64-bit i64 fail cleanly at compile time"):
    val tooBig = Com.Print(AExp.Num(BigInt(Long.MaxValue) + 1))
    assert(WasmCompiler.compile(tooBig).isLeft)
    assert(WasmCompiler.compileWat(tooBig).isLeft)

    val tooSmall = Com.Print(AExp.Num(BigInt(Long.MinValue) - 1))
    assert(WasmCompiler.compile(tooSmall).isLeft)

  test("Squares.scalino emits readable structured WAT"):
    val program = parse(Files.readString(Path.of("examples", "Squares.scalino")))
    val expected =
      """(module
        |  (import "env" "print" (func $print (param i64)))
        |  (func (export "main")
        |    (local $i i64)
        |    i64.const 0
        |    local.set $i
        |    block
        |      loop
        |        local.get $i
        |        i64.const 3
        |        i64.lt_s
        |        i32.eqz
        |        br_if 1
        |        local.get $i
        |        local.get $i
        |        i64.mul
        |        call $print
        |        local.get $i
        |        i64.const 1
        |        i64.add
        |        local.set $i
        |        br 0
        |      end
        |    end
        |  )
        |)
        |""".stripMargin
    assertEquals(WasmCompiler.compileWat(program), Right(expected))

  test("Main.scalino runs in WebAssembly with the same output as the interpreter and VM"):
    val program = parse(Files.readString(Path.of("examples", "Main.scalino")))
    val expected = runBoth(program)
    assertEquals(runWasm(program), WasmResult.Ok(expected))

  test("Squares.scalino runs in WebAssembly with the same output as the interpreter and VM"):
    val program = parse(Files.readString(Path.of("examples", "Squares.scalino")))
    val expected = runBoth(program)
    assertEquals(runWasm(program), WasmResult.Ok(expected))

  test("Primes.scalino runs in WebAssembly with the same output as the interpreter and VM"):
    val program = parse(Files.readString(Path.of("examples", "Primes.scalino")))
    val expected = runBoth(program)
    assertEquals(expected, out(2, 3, 5, 7, 11, 13, 17, 19, 23, 29))
    assertEquals(runWasm(program), WasmResult.Ok(expected))

  test("empty program runs cleanly with no output"):
    assertEquals(runWasm(Com.Skip), WasmResult.Ok(out()))

  test("signed arithmetic, truncating division, nested if/else and while agree with interpreter"):
    val src =
      """var a = 0 - 7;
        |print(a / 2);
        |print(7 / (0 - 2));
        |print(a / (0 - 2));
        |if (a < 0) {
        |  if (false) { print(999); } else { print(42); }
        |}
        |if (true) {
        |  var i = 1;
        |  var sum = 0;
        |  while (i < 5) {
        |    var j = 0;
        |    while (j < i) {
        |      sum = sum + 1;
        |      j = j + 1;
        |    }
        |    i = i + 1;
        |  }
        |  print(sum);
        |}
        |""".stripMargin
    val program = parse(src)
    val expected = runBoth(program)
    assertEquals(runWasm(program), WasmResult.Ok(expected))

  test("64-bit boundary values round-trip through i64 and env.print"):
    val program = Com.Sequence(
      Com.Print(AExp.Num(BigInt(Long.MaxValue))),
      Com.Print(AExp.Num(BigInt(Long.MinValue))),
    )
    val expected = runBoth(program)
    assertEquals(runWasm(program), WasmResult.Ok(expected))

  test("division by zero traps in WebAssembly after printing earlier output"):
    val program = parse(Files.readString(Path.of("examples", "DivZero.scalino")))
    val failure = stuckBoth(program)
    assertEquals(failure, Failure(Stuck.DivisionByZero, out(10)))
    runWasm(program) match
      case WasmResult.Trapped(printed, _) => assertEquals(printed, failure.out)
      case other                          => fail(s"expected WebAssembly trap, got $other")
