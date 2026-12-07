package java.util

/** Entries are never collected: one compile per process, so the leak is bounded and nothing observes it. */
class WeakHashMap[K, V](initialCapacity: Int, loadFactor: Float) extends HashMap[K, V](initialCapacity, loadFactor):
  def this(initialCapacity: Int) = this(initialCapacity, 0.75f)
  def this() = this(16, 0.75f)
  def this(m: Map[_ <: K, _ <: V]) =
    this(math.max(16, (m.size() / 0.75f).toInt + 1), 0.75f)
    putAll(m)
