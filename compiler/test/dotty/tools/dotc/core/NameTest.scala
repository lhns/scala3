package dotty.tools.dotc.core

import Names.*
import NameKinds.DefaultGetterName
import Decorators.*

import org.junit.Test
import org.junit.Assert.*

class NameTest:
  @Test def test(): Unit = {
    val n = termName("hello")
    val tn = n.toTypeName
    assert(tn.toTermName eq n)
    assertFalse(n == tn)
    assertFalse(n eq tn)
    assertFalse(n == EmptyTermName)
  }

  // Hash-ordered member sets must not differ between runs, so no name may use its identity hash code.
  // A simple name's hash is its offset in the name table; the others are derived from it.
  @Test def hashCodesFollowTheNameTable(): Unit = {
    val n = termName("hashed")
    assertEquals(n.hashCode * 31 + 1, n.toTypeName.hashCode)

    def getterHash(num: Int) = (n.hashCode * 31 + DefaultGetterName.tag) * 31 + num
    assertEquals(getterHash(0), DefaultGetterName(n, 0).hashCode)
    assertEquals(getterHash(1), DefaultGetterName(n, 1).hashCode)
  }
