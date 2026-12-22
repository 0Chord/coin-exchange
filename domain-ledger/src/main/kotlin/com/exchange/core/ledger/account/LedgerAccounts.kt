package com.exchange.core.ledger.account

import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId

/** 계정 문자열은 영속 원장과 복구용 해시의 입력이므로 형식을 유지한다. */
object LedgerAccounts {
    private const val USER_PREFIX = "USER:"
    private const val SYSTEM_PREFIX = "SYSTEM:"

    fun available(
        userId: UserId,
        assetId: AssetId,
    ): String = "${USER_PREFIX}${userId.value}:${assetId.value}${UserAccountType.AVAILABLE.suffix}"

    fun hold(
        userId: UserId,
        assetId: AssetId,
    ): String = "${USER_PREFIX}${userId.value}:${assetId.value}${UserAccountType.HOLD.suffix}"

    fun developmentFunding(assetId: AssetId): String = "${SYSTEM_PREFIX}${assetId.value}:DEVELOPMENT_FUNDING"

    fun feeRevenue(assetId: AssetId): String = "${SYSTEM_PREFIX}${assetId.value}:FEE_REVENUE"

    fun isFeeRevenue(
        accountId: String,
        assetId: AssetId,
    ): Boolean = accountId.startsWith(SYSTEM_PREFIX) && accountId == feeRevenue(assetId)

    fun isSystemAccount(
        accountId: String,
        assetId: AssetId,
    ): Boolean {
        if (!accountId.startsWith(SYSTEM_PREFIX)) return false
        return accountId == feeRevenue(assetId) || accountId == developmentFunding(assetId)
    }

    /** 과거 사용자 ID에는 콜론이 들어갈 수 있어 분개 자산과 계정 종류를 뒤에서부터 대조한다. */
    fun parseUserAccount(
        accountId: String,
        assetId: AssetId,
    ): UserLedgerAccount? {
        if (!accountId.startsWith(USER_PREFIX)) return null
        val type =
            when {
                accountId.endsWith(UserAccountType.AVAILABLE.suffix) -> UserAccountType.AVAILABLE
                accountId.endsWith(UserAccountType.HOLD.suffix) -> UserAccountType.HOLD
                else -> return null
            }
        val suffix = ":${assetId.value}${type.suffix}"
        val userEnd = accountId.length - suffix.length
        if (userEnd <= USER_PREFIX.length || !accountId.endsWith(suffix)) return null
        val user = accountId.substring(USER_PREFIX.length, userEnd)
        if (user.isBlank()) return null
        return UserLedgerAccount(UserId(user), type)
    }
}
