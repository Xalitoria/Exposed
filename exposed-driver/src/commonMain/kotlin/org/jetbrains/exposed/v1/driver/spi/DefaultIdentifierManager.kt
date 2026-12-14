package org.jetbrains.exposed.v1.driver.spi

import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi

/**
 * Pure Kotlin Multiplatform [IdentifierManagerApi] implementation configurable per SQL dialect.
 */
class DefaultIdentifierManager(
    override val quoteString: String = "\"",
    override val isUpperCaseIdentifiers: Boolean = false,
    override val isUpperCaseQuotedIdentifiers: Boolean = false,
    override val isLowerCaseIdentifiers: Boolean = true,
    override val isLowerCaseQuotedIdentifiers: Boolean = false,
    override val supportsMixedIdentifiers: Boolean = false,
    override val supportsMixedQuotedIdentifiers: Boolean = true,
    private val vendorKeywords: List<String> = emptyList(),
    override val extraNameCharacters: String = "",
    override val maxColumnNameLength: Int = 63,
) : IdentifierManagerApi() {
    override fun dbKeywords(): List<String> = vendorKeywords

    override val oracleVersion: OracleVersion = OracleVersion.NonOracle

    companion object {
        fun sqlite(): DefaultIdentifierManager = DefaultIdentifierManager(
            quoteString = "\"",
            isUpperCaseIdentifiers = false,
            isUpperCaseQuotedIdentifiers = false,
            isLowerCaseIdentifiers = false,
            isLowerCaseQuotedIdentifiers = false,
            supportsMixedIdentifiers = true,
            supportsMixedQuotedIdentifiers = true,
            maxColumnNameLength = Int.MAX_VALUE
        )

        fun postgres(): DefaultIdentifierManager = DefaultIdentifierManager(
            quoteString = "\"",
            isUpperCaseIdentifiers = false,
            isUpperCaseQuotedIdentifiers = false,
            isLowerCaseIdentifiers = true,
            isLowerCaseQuotedIdentifiers = false,
            supportsMixedIdentifiers = false,
            supportsMixedQuotedIdentifiers = true,
            maxColumnNameLength = 63
        )

        fun mysql(): DefaultIdentifierManager = DefaultIdentifierManager(
            quoteString = "`",
            isUpperCaseIdentifiers = false,
            isUpperCaseQuotedIdentifiers = false,
            isLowerCaseIdentifiers = false,
            isLowerCaseQuotedIdentifiers = false,
            supportsMixedIdentifiers = true,
            supportsMixedQuotedIdentifiers = true,
            maxColumnNameLength = 64
        )
    }
}
