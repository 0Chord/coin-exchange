package com.exchange.core.ledger.transaction

/**
 * 검증을 마친 불변 분개 목록만 공유한다. 해시가 같아도 항목과 순서가 다르면 서로 다른 목록이다.
 * 한도를 초과한 목록은 캐시하지 않는다. 조회도 퇴출 순서를 바꾸므로 같은 잠금으로 보호한다.
 */
internal class LedgerPostingListPool(
    private val maxEntries: Int = 256,
    private val maxPostings: Int = 4096,
    private val maxTextLength: Int = 256,
) {
    private val entries = LinkedHashMap<List<LedgerPosting>, List<LedgerPosting>>(16, 0.75f, true)
    private var retainedPostings = 0

    init {
        require(maxEntries > 0 && maxPostings > 0 && maxTextLength > 0)
    }

    @Synchronized
    fun shareValidated(snapshot: List<LedgerPosting>): List<LedgerPosting> {
        if (
            snapshot.size > maxPostings ||
            snapshot.any {
                it.accountId.length > maxTextLength || it.assetId.value.length > maxTextLength
            }
        ) {
            return snapshot
        }
        entries[snapshot]?.let { return it }

        while (entries.size >= maxEntries || retainedPostings > maxPostings - snapshot.size) {
            val oldest = entries.entries.iterator()
            retainedPostings -= oldest.next().key.size
            oldest.remove()
        }
        entries[snapshot] = snapshot
        retainedPostings += snapshot.size
        return snapshot
    }
}
