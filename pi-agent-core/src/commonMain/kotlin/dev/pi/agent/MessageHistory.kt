package dev.pi.agent

import kotlin.concurrent.Volatile

/**
 * Single-writer history. Each published list owns its tail and shares completed blocks.
 * Joining equally sized blocks is binary carry, with at most log2(size) blocks to search.
 * No snapshot references a writer or messages appended after its publication.
 */
internal class MessageHistory(initial: List<AgentMessage> = emptyList()) {
    private val base = ArrayList(initial)
    private var blocks: Block? = null
    private var tail = emptyArray<AgentMessage>()
    private var count = base.size

    @Volatile
    var snapshot: List<AgentMessage> = Snapshot(base, blocks, tail, count)
        private set

    fun add(message: AgentMessage) {
        if (tail.size == 32) {
            var tree: Tree = Leaf(tail)
            var rest = blocks
            while (rest != null && rest.tree.size == tree.size) {
                tree = PairTree(rest.tree, tree)
                rest = rest.older
            }
            blocks = Block(tree, rest)
            tail = arrayOf(message)
        } else {
            tail = tail + message
        }
        snapshot = Snapshot(base, blocks, tail, ++count)
    }

    private class Block(val tree: Tree, val older: Block?)
    private sealed class Tree(val size: Int)
    private class Leaf(val items: Array<AgentMessage>) : Tree(items.size)
    private class PairTree(val left: Tree, val right: Tree) : Tree(left.size + right.size)

    private class Snapshot(
        val base: List<AgentMessage>,
        val blocks: Block?,
        val tail: Array<AgentMessage>,
        override val size: Int,
    ) : AbstractList<AgentMessage>() {
        override fun get(index: Int): AgentMessage {
            if (index !in 0 until size) throw IndexOutOfBoundsException("index=$index size=$size")
            if (index < base.size) return base[index]
            var start = size - tail.size
            if (index >= start) return tail[index - start]
            var block = checkNotNull(blocks)
            while (index < start - block.tree.size) {
                start -= block.tree.size
                block = checkNotNull(block.older)
            }
            var node = block.tree
            var offset = index - (start - node.size)
            while (node is PairTree) {
                if (offset < node.left.size) {
                    node = node.left
                } else {
                    offset -= node.left.size
                    node = node.right
                }
            }
            return (node as Leaf).items[offset]
        }
    }

    companion object {
        fun extends(previous: List<AgentMessage>?, current: List<AgentMessage>): Boolean =
            previous is Snapshot && current is Snapshot && previous.base === current.base && previous.size <= current.size
    }
}

/** True only when both lists are snapshots of the same append-only message history. */
public fun isMessageHistoryExtension(previous: List<AgentMessage>?, current: List<AgentMessage>): Boolean =
    MessageHistory.extends(previous, current)
