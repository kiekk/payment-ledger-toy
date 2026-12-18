package com.kiekk.ledger.api.wallet

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

@ConfigurationProperties("ledger.wallet")
data class WalletProperties(
    val deductionStrategy: DeductionStrategyType = DeductionStrategyType.CONDITIONAL_UPDATE,
    val optimisticMaxRetries: Int = 10,
)

@Configuration(proxyBeanMethods = false)
class WalletConfig {

    @Bean
    fun walletHoldService(
        transactionManager: PlatformTransactionManager,
        repository: WalletRepository,
        jdbc: JdbcClient,
        properties: WalletProperties,
    ) = WalletHoldService(
        transactionTemplate = TransactionTemplate(transactionManager),
        repository = repository,
        strategy = properties.deductionStrategy.create(jdbc),
        maxRetries = properties.optimisticMaxRetries,
    )
}
