package scalino

import org.scalacheck.Gen
import org.scalacheck.Prop.forAll

/** The correctness theorem and its lemmas, checked on random inputs (see `Generators`). */
class PropertySuite extends munit.ScalaCheckSuite:
  import Generators.*

  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(1000)

  property("the theorem: the VM ends where the interpreter does, or is stuck the same way"):
    forAll(program) { case Program(c) =>
      val code = Compiler.compile(c)
      Interpreter.run(c) match
        // ⟨∅, ε, c⟩ ⇓ ⟨σ, ω⟩ implies ⟨0, [], ∅, ε⟩ →* ⟨|C0(c)|, [], σ, ω⟩
        case Right(Interpreter.State(store, out)) =>
          assertEquals(VM.run(code), Right(VM.Config(code.length, Nil, store, out)))
        // stuck for the same reason, after the same output
        case Left(failure) =>
          assertEquals(VM.run(code), Left(failure))
    }

  // The lemma for expressions, from any stack S: this is the induction hypothesis the proof needs.

  property("C(a) pushes the value of a on top of any stack"):
    forAll(aexp(names, 3), store, stack, out) { (a, store, stack, out) =>
      val code = Compiler.compile(a)
      val result = VM.run(code, VM.Config(0, stack, store, out))
      Interpreter.eval(a, store) match
        case Right(n)     => assertEquals(result, Right(VM.Config(code.length, n :: stack, store, out)))
        case Left(reason) => assertEquals(result, Left(Failure(reason, out)))
    }

  property("C(b) pushes 1 or 0 on top of any stack"):
    forAll(bexp(names, 3), store, stack, out) { (b, store, stack, out) =>
      val code = Compiler.compile(b)
      val result = VM.run(code, VM.Config(0, stack, store, out))
      Interpreter.eval(b, store) match
        case Right(holds) =>
          val n = BigInt(if holds then 1 else 0)
          assertEquals(result, Right(VM.Config(code.length, n :: stack, store, out)))
        case Left(reason) => assertEquals(result, Left(Failure(reason, out)))
    }

  property("Cp(c) has the same length for every p, and only jumps inside [p, p + |Cp(c)|]"):
    forAll(program, Gen.choose(0, 100)) { case (Program(c), p) =>
      val code = Compiler.compile(c, p)
      assertEquals(code.length, Compiler.compile(c).length)
      val targets = code.collect { case Instr.Jmp(l) => l; case Instr.Jmpz(l) => l }
      assert(targets.forall(l => p <= l && l <= p + code.length), s"jump outside [$p, ${p + code.length}] in $code")
    }

  property("the .scalinobc format reads back what it writes"):
    forAll(Generators.code) { code =>
      assertEquals(Bytecode.read(Bytecode.write(code)), Right(code))
    }
