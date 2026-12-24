package xsbti

/** Stand-in for zinc's `compiler-interface` enum, which this build does not depend on. */
enum UseScope extends java.lang.Enum[UseScope]:
  case Default, Implicit, PatMatTarget
