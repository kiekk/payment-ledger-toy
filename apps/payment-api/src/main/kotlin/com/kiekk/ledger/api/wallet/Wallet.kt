package com.kiekk.ledger.api.wallet

data class Wallet(
    val id: Long,
    val memberId: Long,
    val balance: Long,
    val held: Long,
    val version: Long,
)

enum class LedgerEntryType { CHARGE, HOLD, CAPTURE, RELEASE, REFUND }

enum class LedgerRefType { PAYMENT, CHARGE_KEY }
