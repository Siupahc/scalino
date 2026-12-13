package scalino

import java.nio.charset.StandardCharsets
import scala.collection.mutable

/** Compiles Scalino abstract syntax directly to WebAssembly 1.0 (binary `.wasm` and
  * human-readable `.wat`).
  *
  * Structured control flow (`if`/`else`, `while`) maps directly to WebAssembly's
  * structured instructions (`if`/`else`/`end`, `block`/`loop`/`br_if`/`br`), so
  * compilation works on the AST rather than the flat bytecode.
  *
  * Semantic relationship to the reference interpreter:
  *   - Scalino's `print(a)` calls an imported host function `env.print : (i64) -> ()`.
  *   - Integers are represented as signed 64-bit `i64` (rather than mathematical `BigInt`);
  *     provided no intermediate value overflows `i64` (and every variable is assigned before
  *     it is read), the exported `main : () -> ()` prints the same sequence of values and
  *     traps on division by zero just like the interpreter and VM.
  */
object WasmCompiler:
  import AExp.*, BExp.*, Com.*

  /** A compile-time error specific to the WebAssembly backend. */
  final case class WasmError(message: String):
    override def toString: String = message

  // WebAssembly 1.0 binary encoding constants.
  private val MagicAndVersion: Array[Byte] = Array(
    0x00, 0x61, 0x73, 0x6D, // \0asm
    0x01, 0x00, 0x00, 0x00, // version 1
  )

  private val SectionType: Byte     = 0x01
  private val SectionImport: Byte   = 0x02
  private val SectionFunction: Byte = 0x03
  private val SectionExport: Byte   = 0x07
  private val SectionCode: Byte     = 0x0A

  private val ValTypeI64: Byte = 0x7E
  private val FuncType: Byte   = 0x60
  private val BlockEmpty: Byte = 0x40
  private val DescFunc: Byte   = 0x00

  private val OpBlock: Byte    = 0x02
  private val OpLoop: Byte     = 0x03
  private val OpIf: Byte       = 0x04
  private val OpElse: Byte     = 0x05
  private val OpEnd: Byte      = 0x0B
  private val OpBr: Byte       = 0x0C
  private val OpBrIf: Byte     = 0x0D
  private val OpCall: Byte     = 0x10
  private val OpLocalGet: Byte = 0x20
  private val OpLocalSet: Byte = 0x21
  private val OpI32Const: Byte = 0x41
  private val OpI64Const: Byte = 0x42
  private val OpI32Eqz: Byte   = 0x45
  private val OpI64LtS: Byte   = 0x53
  private val OpI64Add: Byte   = 0x7C
  private val OpI64Sub: Byte   = 0x7D
  private val OpI64Mul: Byte   = 0x7E
  private val OpI64DivS: Byte  = 0x7F

  private val PrintFuncIndex = 0
  private val MainFuncIndex  = 1

  /** Compiles a program into a self-contained WebAssembly binary module (`.wasm`). */
  def compile(program: Com): Either[WasmError, Array[Byte]] =
    for _ <- checkLiterals(program)
    yield
      val vars    = collectVars(program)
      val indices = vars.zipWithIndex.toMap

      val out = mutable.ArrayBuilder.make[Byte]
      out ++= MagicAndVersion

      // 1. Type section: type 0 = (i64) -> (), type 1 = () -> ()
      writeSection(out, SectionType) { s =>
        writeU32(s, 2)
        s += FuncType; writeU32(s, 1); s += ValTypeI64; writeU32(s, 0)
        s += FuncType; writeU32(s, 0); writeU32(s, 0)
      }

      // 2. Import section: func 0 = (import "env" "print" (func (type 0)))
      writeSection(out, SectionImport) { s =>
        writeU32(s, 1)
        writeName(s, "env")
        writeName(s, "print")
        s += DescFunc
        writeU32(s, 0)
      }

      // 3. Function section: func 1 has type 1
      writeSection(out, SectionFunction) { s =>
        writeU32(s, 1)
        writeU32(s, 1)
      }

      // 4. Export section: (export "main" (func 1))
      writeSection(out, SectionExport) { s =>
        writeU32(s, 1)
        writeName(s, "main")
        s += DescFunc
        writeU32(s, MainFuncIndex)
      }

      // 5. Code section: body of func 1 (main)
      writeSection(out, SectionCode) { s =>
        writeU32(s, 1)
        val body = mutable.ArrayBuilder.make[Byte]
        if vars.isEmpty then writeU32(body, 0)
        else
          writeU32(body, 1) // one local group
          writeU32(body, vars.length)
          body += ValTypeI64

        emitCom(program, indices, body)
        body += OpEnd

        val bodyBytes = body.result()
        writeU32(s, bodyBytes.length)
        s ++= bodyBytes
      }

      out.result()

  /** Compiles a program to WebAssembly Text format (`.wat`), useful for inspection and slides. */
  def compileWat(program: Com): Either[WasmError, String] =
    for _ <- checkLiterals(program)
    yield
      val vars = collectVars(program)
      val sb   = new StringBuilder
      sb.append("(module\n")
      sb.append("  (import \"env\" \"print\" (func $print (param i64)))\n")
      sb.append("  (func (export \"main\")\n")
      for x <- vars do sb.append(s"    (local $$$x i64)\n")
      emitWatCom(program, indent = 4, sb)
      sb.append("  )\n")
      sb.append(")\n")
      sb.toString

  // Validation and variable discovery

  /** Ensures every integer literal fits in signed 64-bit `i64`. */
  private def checkLiterals(c: Com): Either[WasmError, Unit] = c match
    case Skip             => Right(())
    case Assign(_, a)     => checkLiterals(a)
    case Print(a)         => checkLiterals(a)
    case Sequence(c1, c2) => checkLiterals(c1).flatMap(_ => checkLiterals(c2))
    case If(b, c1, c2)    => checkLiterals(b).flatMap(_ => checkLiterals(c1)).flatMap(_ => checkLiterals(c2))
    case While(b, body)   => checkLiterals(b).flatMap(_ => checkLiterals(body))

  private def checkLiterals(b: BExp): Either[WasmError, Unit] = b match
    case True | False => Right(())
    case Lt(a1, a2)   => checkLiterals(a1).flatMap(_ => checkLiterals(a2))

  private def checkLiterals(a: AExp): Either[WasmError, Unit] = a match
    case Var(_) => Right(())
    case Num(n) =>
      if n.isValidLong then Right(())
      else Left(WasmError(s"integer literal $n does not fit in WebAssembly i64"))
    case Op(_, a1, a2) => checkLiterals(a1).flatMap(_ => checkLiterals(a2))
    case Div(a1, a2)   => checkLiterals(a1).flatMap(_ => checkLiterals(a2))

  /** Collects distinct variable names in order of first appearance. */
  private def collectVars(program: Com): Vector[String] =
    val seen = mutable.LinkedHashSet.empty[String]

    def walkA(a: AExp): Unit = a match
      case Var(x)        => seen += x
      case Num(_)        => ()
      case Op(_, a1, a2) => walkA(a1); walkA(a2)
      case Div(a1, a2)   => walkA(a1); walkA(a2)

    def walkB(b: BExp): Unit = b match
      case True | False => ()
      case Lt(a1, a2)   => walkA(a1); walkA(a2)

    def walkC(c: Com): Unit = c match
      case Skip             => ()
      case Assign(x, a)     => walkA(a); seen += x
      case Print(a)         => walkA(a)
      case Sequence(c1, c2) => walkC(c1); walkC(c2)
      case If(b, c1, c2)    => walkB(b); walkC(c1); walkC(c2)
      case While(b, body)   => walkB(b); walkC(body)

    walkC(program)
    seen.toVector

  // Binary instruction emission

  private def emitAExp(a: AExp, locals: Map[String, Int], out: mutable.ArrayBuilder[Byte]): Unit = a match
    case Num(n) =>
      out += OpI64Const
      writeS64(out, n.toLong)
    case Var(x) =>
      out += OpLocalGet
      writeU32(out, locals(x))
    case Op(op, a1, a2) =>
      emitAExp(a1, locals, out)
      emitAExp(a2, locals, out)
      out += (op match
        case ArithOp.Add => OpI64Add
        case ArithOp.Sub => OpI64Sub
        case ArithOp.Mul => OpI64Mul
      )
    case Div(a1, a2) =>
      emitAExp(a1, locals, out)
      emitAExp(a2, locals, out)
      out += OpI64DivS

  private def emitBExp(b: BExp, locals: Map[String, Int], out: mutable.ArrayBuilder[Byte]): Unit = b match
    case True =>
      out += OpI32Const
      writeS32(out, 1)
    case False =>
      out += OpI32Const
      writeS32(out, 0)
    case Lt(a1, a2) =>
      emitAExp(a1, locals, out)
      emitAExp(a2, locals, out)
      out += OpI64LtS

  private def emitCom(c: Com, locals: Map[String, Int], out: mutable.ArrayBuilder[Byte]): Unit = c match
    case Skip => ()
    case Assign(x, a) =>
      emitAExp(a, locals, out)
      out += OpLocalSet
      writeU32(out, locals(x))
    case Print(a) =>
      emitAExp(a, locals, out)
      out += OpCall
      writeU32(out, PrintFuncIndex)
    case Sequence(c1, c2) =>
      emitCom(c1, locals, out)
      emitCom(c2, locals, out)
    case If(b, c1, Skip) =>
      emitBExp(b, locals, out)
      out += OpIf; out += BlockEmpty
      emitCom(c1, locals, out)
      out += OpEnd
    case If(b, c1, c2) =>
      emitBExp(b, locals, out)
      out += OpIf; out += BlockEmpty
      emitCom(c1, locals, out)
      out += OpElse
      emitCom(c2, locals, out)
      out += OpEnd
    case While(b, body) =>
      // block $break (depth 1) { loop $continue (depth 0) { if !b break; body; continue } }
      out += OpBlock; out += BlockEmpty
      out += OpLoop; out += BlockEmpty
      emitBExp(b, locals, out)
      out += OpI32Eqz
      out += OpBrIf; writeU32(out, 1)
      emitCom(body, locals, out)
      out += OpBr; writeU32(out, 0)
      out += OpEnd
      out += OpEnd

  // WAT text emission

  private def emitWatAExp(a: AExp, pad: String, sb: StringBuilder): Unit = a match
    case Num(n) => sb.append(s"${pad}i64.const $n\n")
    case Var(x) => sb.append(s"${pad}local.get $$$x\n")
    case Op(op, a1, a2) =>
      emitWatAExp(a1, pad, sb)
      emitWatAExp(a2, pad, sb)
      val instr = op match
        case ArithOp.Add => "i64.add"
        case ArithOp.Sub => "i64.sub"
        case ArithOp.Mul => "i64.mul"
      sb.append(s"$pad$instr\n")
    case Div(a1, a2) =>
      emitWatAExp(a1, pad, sb)
      emitWatAExp(a2, pad, sb)
      sb.append(s"${pad}i64.div_s\n")

  private def emitWatBExp(b: BExp, pad: String, sb: StringBuilder): Unit = b match
    case True  => sb.append(s"${pad}i32.const 1\n")
    case False => sb.append(s"${pad}i32.const 0\n")
    case Lt(a1, a2) =>
      emitWatAExp(a1, pad, sb)
      emitWatAExp(a2, pad, sb)
      sb.append(s"${pad}i64.lt_s\n")

  private def emitWatCom(c: Com, indent: Int, sb: StringBuilder): Unit =
    val pad = " " * indent
    c match
      case Skip => ()
      case Assign(x, a) =>
        emitWatAExp(a, pad, sb)
        sb.append(s"${pad}local.set $$$x\n")
      case Print(a) =>
        emitWatAExp(a, pad, sb)
        sb.append(s"${pad}call $$print\n")
      case Sequence(c1, c2) =>
        emitWatCom(c1, indent, sb)
        emitWatCom(c2, indent, sb)
      case If(b, c1, Skip) =>
        emitWatBExp(b, pad, sb)
        sb.append(s"${pad}if\n")
        emitWatCom(c1, indent + 2, sb)
        sb.append(s"${pad}end\n")
      case If(b, c1, c2) =>
        emitWatBExp(b, pad, sb)
        sb.append(s"${pad}if\n")
        emitWatCom(c1, indent + 2, sb)
        sb.append(s"${pad}else\n")
        emitWatCom(c2, indent + 2, sb)
        sb.append(s"${pad}end\n")
      case While(b, body) =>
        val inner = " " * (indent + 4)
        sb.append(s"${pad}block\n")
        sb.append(s"$pad  loop\n")
        emitWatBExp(b, inner, sb)
        sb.append(s"${inner}i32.eqz\n")
        sb.append(s"${inner}br_if 1\n")
        emitWatCom(body, indent + 4, sb)
        sb.append(s"${inner}br 0\n")
        sb.append(s"$pad  end\n")
        sb.append(s"${pad}end\n")

  // Binary framing and LEB128 helpers

  private def writeSection(out: mutable.ArrayBuilder[Byte], id: Byte)(
      build: mutable.ArrayBuilder[Byte] => Unit,
  ): Unit =
    val payload = mutable.ArrayBuilder.make[Byte]
    build(payload)
    val bytes = payload.result()
    out += id
    writeU32(out, bytes.length)
    out ++= bytes

  private def writeName(out: mutable.ArrayBuilder[Byte], name: String): Unit =
    val bytes = name.getBytes(StandardCharsets.UTF_8)
    writeU32(out, bytes.length)
    out ++= bytes

  private[scalino] def writeU32(out: mutable.ArrayBuilder[Byte], value: Int): Unit =
    require(value >= 0, s"unsigned LEB128 requires non-negative value, got $value")
    var v = value
    while
      val byte = v & 0x7F
      v >>>= 7
      if v != 0 then
        out += (byte | 0x80).toByte
        true
      else
        out += byte.toByte
        false
    do ()

  private[scalino] def writeS32(out: mutable.ArrayBuilder[Byte], value: Int): Unit =
    writeS64(out, value.toLong)

  private[scalino] def writeS64(out: mutable.ArrayBuilder[Byte], value: Long): Unit =
    var v    = value
    var more = true
    while more do
      val byte    = (v & 0x7FL).toInt
      v >>= 7
      val signBit = (byte & 0x40) != 0
      if (v == 0L && !signBit) || (v == -1L && signBit) then
        more = false
        out += byte.toByte
      else out += (byte | 0x80).toByte
