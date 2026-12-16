# Scalino

Scalino is a small imperative language (IMP with subtraction, integer division and `print`)
together with three ways of running it:

- a **reference interpreter** that follows the big-step semantics rule by rule;
- a **compiler** to a small stack-machine bytecode, and a **VM** that executes it;
- a **WebAssembly backend** that compiles the AST directly to `.wasm` (and `.wat`) for execution in a browser.

Integers are unbounded (signed `i64` in the WebAssembly backend). The test suite checks that the interpreter and the
compiled code agree: same final store, same output, and the same failure when a program
gets stuck.

## Requirements

- JDK 17 or newer (developed with JDK 25)
- [sbt](https://www.scala-sbt.org/download/) — the project pins sbt 2.1.0 and Scala 3.10.1,
  both downloaded automatically on the first run
- [Node.js](https://nodejs.org/) (optional, to run WebAssembly execution tests)

## Build and test

```sh
sbt compile
sbt test
sbt stage       # builds a standalone CLI in target/scalino/bin/scalino(.bat)
sbt install     # stages and links `scalino` into ~/.local/bin
```

## Run

After running `sbt install` (assuming `~/.local/bin` is on your `PATH`), you can invoke
`scalino` directly in any of its modes:

```sh
scalino examples/Main.scalino                 # interpret a program
scalino -compile examples/Squares.scalino     # compile it to examples/Squares.scalinobc
scalino -vm examples/Squares.scalinobc        # run the bytecode on the VM
scalino -wasm examples/Main.scalino           # compile it to WebAssembly (examples/Main.wasm)
scalino -wat examples/Squares.scalino         # emit readable WebAssembly text (examples/Squares.wat)
```

To run a generated `.wasm` file in a browser, open `wasm/runner.html` directly, drop or select the `.wasm` file, and click **Run**.

Without installing to `~/.local/bin`, run `sbt stage` and call `./target/scalino/bin/scalino`
(`.\target\scalino\bin\scalino.bat` on Windows), or run through sbt directly:

```sh
sbt "run examples/Main.scalino"
sbt "run -compile examples/Squares.scalino"
sbt "run -vm examples/Squares.scalinobc"
```

Running `examples/Main.scalino` prints the values one per line:

```
1
2
6
24
12
72
504
```

The bytecode is a plain text file with one instruction per line. Here is
`examples/Squares.scalinobc`:

```
PUSH 0
STORE i
LOAD i
PUSH 3
LT
JMPZ 15
LOAD i
LOAD i
MUL
PRINT
LOAD i
PUSH 1
ADD
STORE i
JMP 2
```

### Errors and exit codes

Values printed by the program go to stdout and errors go to stderr.

| Exit code | Meaning |
| --- | --- |
| 0 | the program ran to completion |
| 1 | nothing was run: bad arguments, missing file, or a static error (syntax, undeclared or redeclared variable) |
| 2 | the program got stuck (division by zero, unbound variable); what it printed before is still shown |

```
$ scalino bad.scalino
bad.scalino:2:7: error: variable 'y' is not declared

$ scalino examples/DivZero.scalino
10
error: stuck: division by zero
```

## Demo

All demo inputs are in `examples/`. After `sbt install` (or using `./target/scalino/bin/scalino`
after `sbt stage`):

1. **Positive example, first 10 prime numbers (`examples/Primes.scalino`)** on the
   reference interpreter and on the stack VM (both print `2, 3, 5, 7, 11, 13, 17, 19, 23, 29`):

   ```sh
   scalino examples/Primes.scalino
   scalino -compile examples/Primes.scalino
   scalino -vm examples/Primes.scalinobc
   ```

2. **WebAssembly in the browser**:

   ```sh
   scalino -wasm examples/Primes.scalino
   scalino -wat examples/Squares.scalino   # optional: inspect readable WAT
   ```

   Open `wasm/runner.html` in any modern browser, load `examples/Primes.wasm`, and click **Run**
   to see the same 10 primes executed natively in WebAssembly.

3. **Negative example, partial output and runtime failure (`examples/DivZero.scalino`)**:

   ```sh
   scalino examples/DivZero.scalino        # prints 10, then "error: stuck: division by zero" (exit 2)
   scalino -wasm examples/DivZero.scalino  # load examples/DivZero.wasm in runner.html -> prints 10, then traps
   ```

## Testing and correctness proof

`sbt test` runs 49 tests across 7 suites (also run in CI on every push):

- **Unit tests** (`ParserSuite`, `SemanticsSuite`, `BytecodeSuite`, `ExamplesSuite`, `WasmSuite`):
  parsing and declaration checks, big-step/VM rules, bytecode formatting, all `examples/*.scalino`
  programs, LEB128 encoding, WAT output, and V8 WebAssembly execution (when `node` is installed).
- **Property-based tests** (`PropertySuite` and `WasmPropertySuite`, 7 ScalaCheck properties ×
  1,000 random programs each):
  - bytecode VM: agreement theorem on both terminating and stuck programs, both expression lemmas
    on arbitrary stacks, jump-target bounds, and `.scalinobc` round-tripping;
  - WebAssembly backend (via a persistent Node.js/V8 worker): binary module validation on all
    generated programs, and agreement with the interpreter on `i64`-safe programs without unbound
    variables, checking printed output, division-by-zero traps, and the final value of every bound
    variable (by appending `print(x)` probes at the end of terminating programs).

To inspect the distribution of randomly generated programs (termination vs. stuck ratio, loop
nesting, value sizes):

```sh
sbt "Test/runMain scalino.GeneratorStats"
```

The paper proof of compiler correctness ($\langle \emptyset, \varepsilon, c \rangle \Downarrow
\langle \sigma, \omega \rangle \implies \langle 0, [], \emptyset, \varepsilon \rangle \to^*_{\mathcal{C}_0(c)}
\langle |\mathcal{C}_0(c)|, [], \sigma, \omega \rangle$) is in `documents/proof.pdf`.

## The language

```
// Prints 0, 1, 4.
var i = 0;
while (i < 3) {
    print(i * i);
    i = i + 1;
}
```

- Statements: `var x = a;`, `x = a;`, `print(a);`, `if (b) { ... } else { ... }`
  (the `else` is optional) and `while (b) { ... }`.
- Arithmetic expressions: integer literals, variables, `+`, `-`, `*`, `/` and parentheses.
  `*` and `/` bind tighter than `+` and `-`, and all are left-associative. `/` truncates
  towards zero, and dividing by zero gets the program stuck.
- Boolean expressions: `true`, `false` and `a1 < a2`.
- A variable must be declared with `var` before it is used, and only once.
- `//` starts a comment that runs to the end of the line.

## Layout

```
src/main/scala/scalino/
  Lexer.scala, Parser.scala   concrete syntax → abstract syntax (with the declaration check)
  Syntax.scala                abstract syntax: AExp, BExp, Com
  Domains.scala               values, stores, outputs, and the ways a program can get stuck
  Interpreter.scala           big-step semantics
  Bytecode.scala              instruction set and the .scalinobc text format
  Compiler.scala              compilation of programs to bytecode
  VM.scala                    the stack machine
  WasmCompiler.scala          AST → WebAssembly 1.0 binary (.wasm) and text (.wat)
  Main.scala                  command-line interface
src/test/scala/scalino/       munit & ScalaCheck test suites, Generators, GeneratorStats
examples/                     sample programs (Main, Squares, Primes, DivZero)
wasm/runner.html              standalone browser runner for compiled .wasm modules
documents/                    correctness proof (proof.pdf), slides, and progress reports
```
