package dev.pik.agent

import kotlin.concurrent.Volatile

private const val TAIL_CAPACITY: Int = 32
private val EMPTY_TAIL: Array<AgentMessage?> = emptyArray()

/**
 * Single-writer append-only message history with O(1) snapshot publication, zero-copy tail appends,
 * O(log N) random access, and O(N) sequential array-chunk iteration.
 *
 * Each published [Snapshot] captures `(base, blocks, tail, tailSize, size)`. The writer only appends
 * into `tail[tailSize]` before publishing a new [Snapshot] via `@Volatile`, and once `tail` reaches
 * [TAIL_CAPACITY] it is frozen permanently into a [Leaf] node and replaced with a fresh tail buffer.
 * Older snapshots never observe later writes.
 */
internal class MessageHistory(initial: List<AgentMessage> = emptyList()) {
    private val base = ArrayList(initial)
    private var blocks: Block? = null
    private var tail: Array<AgentMessage?> = EMPTY_TAIL
    private var tailSize = 0
    private var count = base.size

    @Volatile
    var snapshot: List<AgentMessage> = Snapshot(base, blocks, tail, tailSize, count)
        private set

    fun add(message: AgentMessage) {
        if (tail.isEmpty()) {
            val nextTail = arrayOfNulls<AgentMessage>(TAIL_CAPACITY)
            nextTail[0] = message
            tail = nextTail
            tailSize = 1
        } else if (tailSize == TAIL_CAPACITY) {
            @Suppress("UNCHECKED_CAST")
            var tree: Tree = Leaf(tail as Array<AgentMessage>)
            var rest = blocks
            while (rest != null && rest.tree.size == tree.size) {
                tree = PairTree(rest.tree, tree)
                rest = rest.older
            }
            blocks = Block(tree, rest)
            val nextTail = arrayOfNulls<AgentMessage>(TAIL_CAPACITY)
            nextTail[0] = message
            tail = nextTail
            tailSize = 1
        } else {
            tail[tailSize] = message
            tailSize++
        }
        snapshot = Snapshot(base, blocks, tail, tailSize, ++count)
    }

    private class Block(val tree: Tree, val older: Block?)
    private sealed class Tree(val size: Int)
    private class Leaf(val items: Array<AgentMessage>) : Tree(items.size)
    private class PairTree(val left: Tree, val right: Tree) : Tree(left.size + right.size)

    private class Snapshot(
        val base: ArrayList<AgentMessage>,
        val blocks: Block?,
        val tail: Array<AgentMessage?>,
        val tailSize: Int,
        override val size: Int,
    ) : AbstractList<AgentMessage>() {
        override fun get(index: Int): AgentMessage {
            if (index !in 0 until size) throw IndexOutOfBoundsException("index=$index size=$size")
            if (index < base.size) return base[index]
            var start = size - tailSize
            if (index >= start) return tail[index - start]!!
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

        override fun iterator(): Iterator<AgentMessage> =
            SnapshotIterator(base, blocks, tail, tailSize, size)

        override fun listIterator(): ListIterator<AgentMessage> = SnapshotListIterator(0)

        override fun listIterator(index: Int): ListIterator<AgentMessage> {
            if (index !in 0..size) throw IndexOutOfBoundsException("index=$index size=$size")
            return SnapshotListIterator(index)
        }

        /**
         * Strictly O(N) forward iterator streaming contiguous arrays (`base` -> `Leaf[32]` -> `tail`)
         * using a bounded O(log N) iterative DFS stack with zero per-element tree traversal.
         */
        private class SnapshotIterator(
            private val base: ArrayList<AgentMessage>,
            private val blocks: Block?,
            private val tail: Array<AgentMessage?>,
            private val tailSize: Int,
            private val totalSize: Int,
        ) : Iterator<AgentMessage> {
            private var cursor: Int = 0
            private val baseSize: Int = base.size
            private var leafItems: Array<out AgentMessage?> = EMPTY_TAIL
            private var leafPos: Int = 0
            private var leafEnd: Int = 0
            private var treeStack: Array<Tree?>? = null
            private var stackTop: Int = 0
            private var enteredBlocks: Boolean = false
            private var enteredTail: Boolean = false

            override fun hasNext(): Boolean = cursor < totalSize

            override fun next(): AgentMessage {
                val p = leafPos
                if (p < leafEnd) {
                    cursor++
                    leafPos = p + 1
                    @Suppress("UNCHECKED_CAST")
                    return leafItems[p] as AgentMessage
                }
                return nextSlow()
            }

            private fun nextSlow(): AgentMessage {
                val c = cursor
                if (c >= totalSize) throw NoSuchElementException()
                if (c < baseSize) {
                    cursor = c + 1
                    return base[c]
                }
                advanceChunk()
                val p = leafPos
                cursor = c + 1
                leafPos = p + 1
                @Suppress("UNCHECKED_CAST")
                return leafItems[p] as AgentMessage
            }

            private fun advanceChunk() {
                if (!enteredBlocks) {
                    enteredBlocks = true
                    var b = blocks
                    if (b != null) {
                        val stack = arrayOfNulls<Tree>(64)
                        var top = 0
                        while (b != null) {
                            stack[top++] = b.tree
                            b = b.older
                        }
                        treeStack = stack
                        stackTop = top
                    }
                }
                val stack = treeStack
                if (stack != null && stackTop > 0) {
                    var node = stack[--stackTop]!!
                    stack[stackTop] = null
                    while (node is PairTree) {
                        stack[stackTop++] = node.right
                        node = node.left
                    }
                    val items = (node as Leaf).items
                    leafItems = items
                    leafPos = 0
                    leafEnd = items.size
                    return
                }
                if (!enteredTail && tailSize > 0) {
                    enteredTail = true
                    leafItems = tail
                    leafPos = 0
                    leafEnd = tailSize
                    return
                }
                throw NoSuchElementException()
            }
        }

        /**
         * Bidirectional [ListIterator] caching the active 32-element [Leaf]/tail chunk so both
         * forward and reverse scans perform O(1) array loads within each chunk.
         */
        private inner class SnapshotListIterator(startIndex: Int) : ListIterator<AgentMessage> {
            private var cursor: Int = startIndex
            private val baseSize: Int = base.size
            private var chunk: Array<out AgentMessage?>? = null
            private var chunkStart: Int = -1
            private var chunkEnd: Int = -1

            override fun hasNext(): Boolean = cursor < size
            override fun hasPrevious(): Boolean = cursor > 0
            override fun nextIndex(): Int = cursor
            override fun previousIndex(): Int = cursor - 1

            override fun next(): AgentMessage {
                val idx = cursor
                if (idx >= size) throw NoSuchElementException()
                cursor = idx + 1
                return readAt(idx)
            }

            override fun previous(): AgentMessage {
                val idx = cursor - 1
                if (idx < 0) throw NoSuchElementException()
                cursor = idx
                return readAt(idx)
            }

            private fun readAt(index: Int): AgentMessage {
                if (index < baseSize) return base[index]
                if (index in chunkStart until chunkEnd) {
                    return chunk!![index - chunkStart]!!
                }
                loadChunkFor(index)
                return chunk!![index - chunkStart]!!
            }

            private fun loadChunkFor(index: Int) {
                var start = size - tailSize
                if (index >= start) {
                    chunk = tail
                    chunkStart = start
                    chunkEnd = size
                    return
                }
                var block = checkNotNull(blocks)
                while (index < start - block.tree.size) {
                    start -= block.tree.size
                    block = checkNotNull(block.older)
                }
                var nodeStart = start - block.tree.size
                var node = block.tree
                var offset = index - nodeStart
                while (node is PairTree) {
                    if (offset < node.left.size) {
                        node = node.left
                    } else {
                        nodeStart += node.left.size
                        offset -= node.left.size
                        node = node.right
                    }
                }
                val items = (node as Leaf).items
                chunk = items
                chunkStart = nodeStart
                chunkEnd = nodeStart + items.size
            }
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
