package scalino

import org.scalacheck.{Arbitrary, Gen}

/** A generated program. Counterexamples are printed with `toString`, so it shows the program in
  * the abstract notation rather than as a tree of constructors.
  */
final case class Program(com: Com):
  override def toString: String = com.show

/** Random well-formed Scalino programs, and the other inputs of the properties.
  *
  * A program only reads a variable after a `var` for it, as the parser requires. Since a
  * declaration inside an `if` or a loop body may not run, a program can still read a variable
  * that has not been assigned: it is then stuck, which the properties also check.
  *
  * Every generated program terminates: a loop is always
  * `i := 0; while i < k do (c; i := i + 1)` with a small k, where the counter i cannot be
  * assigned by c.
  */
object Generators:
  import AExp.*, BExp.*, Com.*

  /** The variables a program can declare and assign. Loop counters are not among them. */
  val names: Vector[String] = Vector("x", "y", "z")

  /** At most this many loops nested in each other, and at most this many iterations each.
    * Values are unbounded and x := x * x doubles the number of digits of x, so the number of
    * times a loop body can run must stay small: see `GeneratorStats` for the largest values.
    */
  val maxDepth = 2
  val maxIterations = 4

  // Expressions

  val num: Gen[AExp] = Gen.choose(-5, 5).map(n => Num(BigInt(n)))

  /** An arithmetic expression that only reads variables of `scope`. */
  def aexp(scope: Vector[String], depth: Int): Gen[AExp] =
    val leaf = if scope.isEmpty then num else Gen.oneOf(num, Gen.oneOf(scope).map(Var(_)))
    if depth <= 0 then leaf
    else
      val sub = aexp(scope, depth - 1)
      Gen.frequency(
        3 -> leaf,
        3 -> (for op <- Gen.oneOf(ArithOp.values.toSeq); a1 <- sub; a2 <- sub yield Op(op, a1, a2)),
        1 -> (for a1 <- sub; a2 <- sub yield Div(a1, a2)),
      )

  def bexp(scope: Vector[String], depth: Int): Gen[BExp] =
    Gen.frequency(
      1 -> Gen.const(True),
      1 -> Gen.const(False),
      6 -> (for a1 <- aexp(scope, depth); a2 <- aexp(scope, depth) yield Lt(a1, a2)),
    )

  // Commands. Each generator returns the command and the variables declared after it.

  type Scoped = (Com, Vector[String])

  /** n commands in sequence, each in the scope left by the previous one. */
  def commands(scope: Vector[String], depth: Int, n: Int): Gen[Scoped] =
    if n == 0 then Gen.const((Skip, scope))
    else if n == 1 then command(scope, depth)
    else
      for
        (c1, scope1) <- command(scope, depth)
        (c2, scope2) <- commands(scope1, depth, n - 1)
      yield (Sequence(c1, c2), scope2)

  def command(scope: Vector[String], depth: Int): Gen[Scoped] =
    val assign =
      for
        x <- Gen.oneOf(names)
        a <- aexp(scope, 2)
      yield (Assign(x, a), if scope.contains(x) then scope else scope :+ x)
    val print = aexp(scope, 2).map(a => (Print(a), scope))
    if depth >= maxDepth then Gen.frequency(3 -> assign, 2 -> print)
    else Gen.frequency(3 -> assign, 2 -> print, 1 -> conditional(scope, depth), 2 -> loop(scope, depth))

  /** A sequence of 0 to 3 commands, as the body of an `if` or a loop. */
  def block(scope: Vector[String], depth: Int): Gen[Scoped] =
    Gen.choose(0, 3).flatMap(commands(scope, depth, _))

  def conditional(scope: Vector[String], depth: Int): Gen[Scoped] =
    for
      b                  <- bexp(scope, 1)
      (thenCom, scope1) <- block(scope, depth + 1)
      (elseCom, scope2) <- block(scope, depth + 1)
    yield (If(b, thenCom, elseCom), (scope1 ++ scope2).distinct)

  /** i := 0; while i < k do (c; i := i + 1). The counter is named after the depth, so the
    * counters of nested loops are different variables.
    */
  def loop(scope: Vector[String], depth: Int): Gen[Scoped] =
    val i = s"i$depth"
    for
      k              <- Gen.choose(0, maxIterations)
      (body, scope1) <- block(if scope.contains(i) then scope else scope :+ i, depth + 1)
    yield
      val step = Assign(i, Op(ArithOp.Add, Var(i), Num(1)))
      (Sequence(Assign(i, Num(0)), While(Lt(Var(i), Num(k)), Sequence(body, step))), scope1)

  /** A whole program: its number of top-level commands grows with the size parameter. */
  val program: Gen[Program] =
    Gen.sized(size => Gen.choose(1, 2 + size / 10).flatMap(commands(Vector.empty, 0, _)))
      .map((com, _) => Program(com))

  // Inputs of the lemmas: stores, stacks and machine code.

  val value: Gen[Value] = Gen.choose(-100, 100).map(BigInt(_))

  /** A store that binds some of `names`, so expressions over `names` may read an unbound one. */
  val store: Gen[Store] =
    Gen.someOf(names).flatMap(xs => Gen.listOfN(xs.size, value).map(xs.zip(_).toMap))

  val stack: Gen[List[Value]] = Gen.choose(0, 4).flatMap(Gen.listOfN(_, value))

  val out: Gen[Out] = Gen.choose(0, 3).flatMap(Gen.containerOfN[Vector, Value](_, value))

  val instr: Gen[Instr] =
    val name = Gen.oneOf(names)
    val target = Gen.choose(0, 1000)
    Gen.oneOf(
      Arbitrary.arbitrary[BigInt].map(Instr.Push(_)),
      name.map(Instr.Load(_)),
      name.map(Instr.Store(_)),
      Gen.oneOf(ArithOp.values.toSeq).map(Instr.Op(_)),
      Gen.const(Instr.Div),
      Gen.const(Instr.Lt),
      Gen.const(Instr.Print),
      target.map(Instr.Jmp(_)),
      target.map(Instr.Jmpz(_)),
    )

  val code: Gen[Code] = Gen.containerOf[Vector, Instr](instr)
