package dotty.tools.dotc.sbt

/** Local stand-ins for `xsbti.api.DependencyContext`/`xsbti.UseScope` (from zinc's
 *  `compiler-interface`, which has no Scala Native build). No `xsbti.AnalysisCallback`
 *  drives this compiler, so `DependencyRecorder` (also used by `Synthesizer`, `Typer`
 *  and `Inlining`) only records and iterates these locally.
 *
 *  Same member names as their `xsbti` originals, so callers are unchanged
 *  beyond the import.
 */
enum DependencyContext derives CanEqual:
  case DependencyByMemberRef, DependencyByInheritance, LocalDependencyByInheritance, DependencyByMacroExpansion

enum UseScope derives CanEqual:
  case Default, PatMatTarget
