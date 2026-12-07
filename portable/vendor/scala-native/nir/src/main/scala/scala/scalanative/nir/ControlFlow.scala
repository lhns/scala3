package scala.scalanative
package nir

import scala.collection.mutable

import util.unsupported

/** Analysis that's used to answer following questions:
 *
 *  * What are the predecessors of given block?
 *
 *  * What are the successors of given block?
 */
private[scalanative] object ControlFlow {
  final case class Edge(from: Block, to: Block, next: Next)

  final case class Block(
      id: Local,
      params: Seq[Val.Local],
      insts: Seq[Inst],
      isEntry: Boolean
  )(implicit val pos: SourcePosition) {
    // ArrayBuffer, not UnrolledBuffer: a block has one or two edges each
    // way, and an empty UnrolledBuffer is a ClassTag, the buffer, a node and
    // a 32-slot array (built reflectively). Graphs are built per function by
    // UseDef, Opt.removeDeadBlocks and LinktimeValueResolver.
    val inEdges = new mutable.ArrayBuffer[Edge](2)
    val outEdges = new mutable.ArrayBuffer[Edge](2)

    lazy val splitCount: Int = {
      var count = 0
      insts.foreach {
        case Inst.Let(_, _: Op.Call, unwind) if unwind ne Next.None =>
          count += 1
        case _ =>
          ()
      }
      count
    }

    def pred = inEdges.map(_.from)
    def succ = outEdges.map(_.to)
    def label = Inst.Label(id, params)
    def show = id.show
  }

  final class Graph(
      val entry: Block,
      val all: Seq[Block],
      blocksById: mutable.LongMap[Block]
  ) {

    // `find` is public API (mutable.Map[Local, Block], used well beyond this
    // file) but DirectCodeGen -- the hot path -- never touches it, only the
    // legacy Lower.scala backend does. Building it eagerly meant boxing every
    // block id/Local/Tuple2 on every Graph construction for nothing on the
    // hot path. Lazy + built once from the unboxed LongMap on first access.
    lazy val find: mutable.Map[Local, Block] = {
      val m = mutable.Map.empty[Local, Block]
      blocksById.foreach { case (id, b) => m(Local(id)) = b }
      m
    }
  }

  object Graph {
    def apply(insts: Seq[Inst]): Graph = {
      assert(insts.nonEmpty)

      // Single linear pass: for every label, record its start index and the
      // index of the terminating control-flow instruction that closes its
      // body. Doing this once avoids re-scanning `insts` with `indexWhere`
      // for every block, which made Graph construction O(n^2) on large
      // generated functions.
      //
      // Keyed by the raw Long id (mutable.LongMap), not by Local itself: a
      // generic mutable.Map[Local, _] boxes every Local (an AnyVal wrapping
      // a Long) on every insert/lookup, which shows up as its own hot
      // allocation site (ControlFlow$Graph$$anon$1.applyOrElse et al.) once
      // the O(n^2) rescan above is fixed and this becomes the dominant cost
      // on large generated functions. LongMap has no such boxing.
      val locations = mutable.LongMap.empty[(Int, Inst.Label)]
      val blockEnd = mutable.LongMap.empty[Int]
      locally {
        var i = 0
        var pendingLabel: Long = -1L
        var hasPending = false
        insts.foreach { inst =>
          inst match {
            case inst: Inst.Label =>
              locations(inst.id.id) = (i, inst)
              pendingLabel = inst.id.id
              hasPending = true
            case _: Inst.Cf if hasPending =>
              blockEnd(pendingLabel) = i
              hasPending = false
            case _ => ()
          }

          i += 1
        }
      }

      val blocks = mutable.LongMap.empty[Block]
      var todo = List.empty[Block]

      def edge(from: Block, to: Block, next: Next) = {
        val e = Edge(from, to, next)
        from.outEdges += e
        to.inEdges += e
      }

      def block(local: Local)(implicit pos: SourcePosition): Block =
        blocks.getOrElseUpdate(
          local.id, {
            val (k, Inst.Label(n, params)) = locations(local.id)

            // copy all instruction up until and including
            // first control-flow instruction after the label
            val firstInst = k + 1
            val body = insts.slice(firstInst, blockEnd(local.id) + 1)

            val block = Block(n, params, body, isEntry = k == 0)
            todo ::= block
            block
          }
        )

      def visit(node: Block): Unit = {
        val insts :+ cf = node.insts: @unchecked
        insts.foreach {
          case inst @ Inst.Let(_, op, unwind) if unwind ne Next.None =>
            edge(node, block(unwind.id)(inst.pos), unwind)
          case _ =>
            ()
        }
        implicit val pos: SourcePosition = cf.pos

        cf match {
          case _: Inst.Ret =>
            ()
          case Inst.Jump(next) =>
            edge(node, block(next.id), next)
          case Inst.If(_, next1, next2) =>
            edge(node, block(next1.id), next1)
            edge(node, block(next2.id), next2)
          case Inst.LinktimeIf(_, next1, next2) =>
            edge(node, block(next1.id), next1)
            edge(node, block(next2.id), next2)
          case Inst.Switch(_, default, cases) =>
            edge(node, block(default.id), default)
            cases.foreach { case_ => edge(node, block(case_.id), case_) }
          case Inst.Throw(_, next) =>
            if (next ne Next.None) {
              edge(node, block(next.id), next)
            }
          case Inst.Unreachable(next) =>
            if (next ne Next.None) {
              edge(node, block(next.id), next)
            }
          case inst =>
            unsupported(inst)
        }
      }

      val entryInst = insts.head.asInstanceOf[Inst.Label]
      val entry = block(entryInst.id)(entryInst.pos)

      // No separate "visited" set needed: `block()` only ever pushes a given
      // local onto `todo` the FIRST time it's discovered (getOrElseUpdate),
      // so every element popped here is visited exactly once already.
      while (todo.nonEmpty) {
        val block = todo.head
        todo = todo.tail
        visit(block)
      }

      val all = insts.collect {
        case Inst.Label(id, _) if blocks.contains(id.id) =>
          blocks(id.id)
      }

      new Graph(entry, all, blocks)
    }
  }

  def removeDeadBlocks(insts: Seq[Inst]): Seq[Inst] = {
    val cfg = ControlFlow.Graph(insts)
    val buf = new nir.InstructionBuilder()(Fresh(insts))

    cfg.all.foreach { b =>
      buf += b.label
      buf ++= b.insts
    }

    buf.toSeq
  }
}
