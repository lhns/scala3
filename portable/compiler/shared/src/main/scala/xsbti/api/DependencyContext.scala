package xsbti.api

/** Stand-in for zinc's `compiler-interface` enum, which this build does not depend on. */
enum DependencyContext extends java.lang.Enum[DependencyContext]:
  case DependencyByMemberRef, DependencyByInheritance, LocalDependencyByInheritance, DependencyByMacroExpansion
