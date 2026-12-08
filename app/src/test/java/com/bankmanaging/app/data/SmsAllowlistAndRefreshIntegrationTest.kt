package com.bankmanaging.app.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.bankmanaging.app.model.CurrencyUnit
import com.bankmanaging.app.model.DefaultSmsPatterns
import com.bankmanaging.app.model.PersianDate
import com.bankmanaging.app.model.SmsPattern
import com.bankmanaging.app.model.TransactionFilter
import com.bankmanaging.app.model.TransactionKind
import com.bankmanaging.app.viewmodel.FinancialDataIntegrity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.SecureRandom
import java.util.Calendar
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Unit and integration tests verifying the unified bank sender allowlist, lazy BODY privacy
 * enforcement, built-in/custom/disabled pattern handling, READ_SMS permission error handling,
 * legacy preference migration preservation, end-to-end financial report generation after refresh,
 * and identical BackgroundAlertProcessor behavior.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SmsAllowlistAndRefreshIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val fixedToday = PersianDate(1404, 8, 15)
    private val fixedMonthRange = PersianDate(1404, 8, 1) to PersianDate(1404, 8, 30)
    private val fixedTodayMillis: Long = run {
        val (gy, gm, gd) = PersianDate.toGregorian(fixedToday.year, fixedToday.month, fixedToday.day)
        Calendar.getInstance().apply {
            set(Calendar.YEAR, gy)
            set(Calendar.MONTH, gm - 1)
            set(Calendar.DAY_OF_MONTH, gd)
            set(Calendar.HOUR_OF_DAY, 14)
            set(Calendar.MINUTE, 30)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private class TrackingSmsRow(
        override val id: Long,
        override val address: String,
        private val body: String,
        override val timestampMillis: Long
    ) : SmsInboxRow {
        var bodyReadCount: Int = 0
            private set

        override fun readBody(): String {
            bodyReadCount++
            return body
        }
    }

    private class TestCipher : SensitiveDataCipher {
        var key: SecretKey? = generateKey()

        override fun isEncryptedValue(value: String?): Boolean = AesGcmEnvelope.isEncryptedValue(value)
        override fun hasSupportedEnvelope(value: String?): Boolean = AesGcmEnvelope.hasSupportedEnvelope(value)

        override fun encrypt(plaintext: String, allowCreateKey: Boolean): EncryptResult {
            val k = key ?: if (allowCreateKey) generateKey().also { key = it }
            else return EncryptResult.Failure(CryptoError.KeyMissing)
            return AesGcmEnvelope.encryptWithKey(plaintext, k)
        }

        override fun decrypt(encoded: String): DecryptResult {
            return AesGcmEnvelope.decryptWithKeyProvider(encoded) {
                key?.let { KeyLookupResult.Found(it) } ?: KeyLookupResult.Failure(CryptoError.KeyMissing)
            }
        }

        override fun resetKey(): KeyResetResult {
            key = null
            return KeyResetResult.Success
        }

        companion object {
            fun generateKey(): SecretKey {
                val bytes = ByteArray(32)
                SecureRandom().nextBytes(bytes)
                return SecretKeySpec(bytes, "AES")
            }
        }
    }

    private fun TestScope.createDataStore(name: String): DataStore<Preferences> {
        val file = File(tempFolder.root, "$name.preferences_pb")
        return PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { file }
        )
    }

    // 1. Enabled built-in pattern senderKeywords are included and accepted
    @Test
    fun enabledBuiltInPatternSenderKeyword_isIncludedAndAccepted() {
        val effective = SmsParser.buildEffectiveSenders(
            userSenders = emptyList(),
            patterns = DefaultSmsPatterns.allDefaults
        )

        assertTrue(effective.isNotEmpty())
        assertTrue(SmsParser.isSenderAllowed("BluBank", effective))
        assertTrue(SmsParser.isSenderAllowed("Blu", effective))
        assertTrue(SmsParser.isSenderAllowed("+982000400", effective))
        assertTrue(SmsParser.isSenderAllowed("BankMellat", effective))
        assertTrue(SmsParser.isSenderAllowed("+982000333", effective))
        assertTrue(SmsParser.isSenderAllowed("30003303", effective))
        assertTrue(SmsParser.isSenderAllowed("BMI", effective))
        assertTrue(SmsParser.isSenderAllowed("+98980017", effective))
        assertTrue(SmsParser.isSenderAllowed("700717", effective))
        assertTrue(SmsParser.isSenderAllowed("Saman", effective))
        assertTrue(SmsParser.isSenderAllowed("Pasargad", effective))
        assertTrue(SmsParser.isSenderAllowed("+982000800", effective))
    }

    // 2. Mellat, Melli, and BluBank SMS with built-in sender variants (names, short codes, +98/0098, Persian digits)
    @Test
    fun builtInMellatMelliAndBluBankSenders_areReadAndParsedCorrectly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val rows = listOf(
            TrackingSmsRow(
                id = 101L,
                address = "+982000333",
                body = DefaultSmsPatterns.mellatBank.sampleSms,
                timestampMillis = fixedTodayMillis
            ),
            TrackingSmsRow(
                id = 102L,
                address = "Bank Mellat",
                body = """
                    بانک ملت
                    واریز: 12,000,000 ریال
                    مانده: 30,320,000 ریال
                    1404/08/15 12:15
                """.trimIndent(),
                timestampMillis = fixedTodayMillis
            ),
            TrackingSmsRow(
                id = 103L,
                address = "+98980017",
                body = DefaultSmsPatterns.melliBank.sampleSms,
                timestampMillis = fixedTodayMillis
            ),
            TrackingSmsRow(
                id = 104L,
                address = "BMI",
                body = """
                    بانک ملی ایران
                    واریز وجه
                    مبلغ: 5,000,000+ ریال
                    مانده: 59,100,000 ریال
                    1404/08/15 16:30
                """.trimIndent(),
                timestampMillis = fixedTodayMillis
            ),
            TrackingSmsRow(
                id = 105L,
                address = "00982000400",
                body = DefaultSmsPatterns.bluBank.sampleSms,
                timestampMillis = fixedTodayMillis
            ),
            TrackingSmsRow(
                id = 106L,
                address = "۲۰۰۰۴۰۰",
                body = """
                    بلوبانک
                    برداشت پول
                    مبلغ 3,000,000 ریال
                    موجودی حساب: 39,500,000 ریال
                    15:10
                    1404.08.15
                """.trimIndent(),
                timestampMillis = fixedTodayMillis
            )
        )

        val repo = SmsRepository(
            permissionChecker = { true },
            inboxSource = { onRow -> rows.forEach(onRow) },
            ioDispatcher = dispatcher
        )

        val result = repo.readBankTransactionsResult(
            senders = emptyList(),
            patterns = DefaultSmsPatterns.allDefaults
        )

        assertTrue(result is SmsReadResult.Success)
        val txs = (result as SmsReadResult.Success).transactions
        assertEquals(6, txs.size)
        rows.forEach { assertEquals(1, it.bodyReadCount) }

        val mellatOutcome = txs.first { it.id == 101L }
        assertEquals("بانک ملت", mellatOutcome.bankName)
        assertEquals(TransactionKind.OUTCOME, mellatOutcome.kind)
        assertEquals(245_000L, mellatOutcome.amountToman)

        val mellatIncome = txs.first { it.id == 102L }
        assertEquals("بانک ملت", mellatIncome.bankName)
        assertEquals(TransactionKind.INCOME, mellatIncome.kind)
        assertEquals(1_200_000L, mellatIncome.amountToman)

        val melliOutcome = txs.first { it.id == 103L }
        assertEquals("بانک ملی", melliOutcome.bankName)
        assertEquals(TransactionKind.OUTCOME, melliOutcome.kind)
        assertEquals(800_000L, melliOutcome.amountToman)

        val melliIncome = txs.first { it.id == 104L }
        assertEquals("بانک ملی", melliIncome.bankName)
        assertEquals(TransactionKind.INCOME, melliIncome.kind)
        assertEquals(500_000L, melliIncome.amountToman)

        val bluIncome = txs.first { it.id == 105L }
        assertEquals("بلوبانک", bluIncome.bankName)
        assertEquals(TransactionKind.INCOME, bluIncome.kind)
        assertEquals(1_500_000L, bluIncome.amountToman)

        val bluOutcome = txs.first { it.id == 106L }
        assertEquals("بلوبانک", bluOutcome.bankName)
        assertEquals(TransactionKind.OUTCOME, bluOutcome.kind)
        assertEquals(300_000L, bluOutcome.amountToman)
    }

    // 3. User with zero manual senders can still use enabled built-in patterns seamlessly
    @Test
    fun noManualUserSenders_builtInPatternsStillReadBankTransactions() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bluRow = TrackingSmsRow(
            id = 201L,
            address = "BluBank",
            body = DefaultSmsPatterns.bluBank.sampleSms,
            timestampMillis = fixedTodayMillis
        )
        val repo = SmsRepository(
            permissionChecker = { true },
            inboxSource = { onRow -> onRow(bluRow) },
            ioDispatcher = dispatcher
        )

        val txs = repo.readBankTransactions(
            senders = emptyList(),
            patterns = DefaultSmsPatterns.allDefaults
        )

        assertEquals(1, txs.size)
        assertEquals(1, bluRow.bodyReadCount)
        assertEquals("بلوبانک", txs.first().bankName)
        assertEquals(1_500_000L, txs.first().amountToman)
    }

    // 4. Enabled custom pattern senders AND manual user senders continue to work
    @Test
    fun enabledCustomPatternAndManualUserSenders_continueToWork() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val customPattern = SmsPattern(
            id = "custom_tejarat",
            name = "بانک تجارت سفارشی",
            bankDisplayName = "بانک تجارت",
            senderKeywords = listOf("TejaratBank", "2000777"),
            isBuiltIn = false,
            isEnabled = true,
            currencyUnit = CurrencyUnit.TOMAN,
            incomeKeywords = listOf("واریز"),
            outcomeKeywords = listOf("برداشت"),
            amountKeywords = listOf("مبلغ"),
            balanceKeywords = listOf("مانده")
        )
        val customRow = TrackingSmsRow(
            id = 301L,
            address = "+982000777",
            body = "بانک تجارت\nبرداشت\nمبلغ: 450,000 تومان\nمانده: 2,000,000 تومان\n1404/08/15 10:00",
            timestampMillis = fixedTodayMillis
        )
        val manualUserSenderRow = TrackingSmsRow(
            id = 302L,
            address = "+985000999",
            body = "بانک رفاه\nواریز به حساب\nمبلغ: 6,000,000 ریال\nمانده: 10,000,000 ریال\n1404/08/15 11:00",
            timestampMillis = fixedTodayMillis
        )

        val repo = SmsRepository(
            permissionChecker = { true },
            inboxSource = { onRow ->
                onRow(customRow)
                onRow(manualUserSenderRow)
            },
            ioDispatcher = dispatcher
        )

        val result = repo.readBankTransactionsResult(
            senders = listOf("5000999"),
            patterns = listOf(customPattern) + DefaultSmsPatterns.allDefaults
        )

        assertTrue(result is SmsReadResult.Success)
        val txs = (result as SmsReadResult.Success).transactions
        assertEquals(2, txs.size)
        assertEquals(1, customRow.bodyReadCount)
        assertEquals(1, manualUserSenderRow.bodyReadCount)

        val customTx = txs.first { it.id == 301L }
        assertEquals("بانک تجارت", customTx.bankName)
        assertEquals(450_000L, customTx.amountToman)

        val manualTx = txs.first { it.id == 302L }
        assertEquals(TransactionKind.INCOME, manualTx.kind)
        assertEquals(600_000L, manualTx.amountToman)
    }

    // 5. Unauthorized senders are rejected BEFORE reading BODY (bodyReadCount == 0)
    @Test
    fun unauthorizedSender_isRejectedAndBodyIsNeverRead() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val unauthorizedRows = listOf(
            TrackingSmsRow(401L, "+989123456789", "سلام، پول رو واریز کردم 5,000,000 تومان", fixedTodayMillis),
            TrackingSmsRow(402L, "Snapp", "کد تخفیف 500,000 ریالی", fixedTodayMillis),
            TrackingSmsRow(403L, "2000", "تبلیغات عمومی مبلغ 1,000,000 ریال", fixedTodayMillis),
            TrackingSmsRow(404L, "3000", "پیامک انبوه تبلیغاتی", fixedTodayMillis),
            TrackingSmsRow(405L, "me", "کوتاه نامعتبر", fixedTodayMillis),
            TrackingSmsRow(406L, "", "خالی", fixedTodayMillis)
        )
        val allowedRow = TrackingSmsRow(
            id = 407L,
            address = "BankMellat",
            body = DefaultSmsPatterns.mellatBank.sampleSms,
            timestampMillis = fixedTodayMillis
        )

        val repo = SmsRepository(
            permissionChecker = { true },
            inboxSource = { onRow ->
                unauthorizedRows.forEach(onRow)
                onRow(allowedRow)
            },
            ioDispatcher = dispatcher
        )

        val result = repo.readBankTransactionsResult(
            senders = emptyList(),
            patterns = DefaultSmsPatterns.allDefaults
        )

        assertTrue(result is SmsReadResult.Success)
        val txs = (result as SmsReadResult.Success).transactions
        assertEquals(1, txs.size)
        assertEquals(407L, txs.first().id)
        assertEquals(1, allowedRow.bodyReadCount)

        // Privacy invariant: BODY column was NEVER touched for any unauthorized sender
        unauthorizedRows.forEach { row ->
            assertEquals(
                "BODY must never be read for unauthorized sender '${row.address}'",
                0,
                row.bodyReadCount
            )
        }
    }

    // 6. Disabled built-in pattern does NOT allow its senders unless explicitly configured by user
    @Test
    fun disabledBuiltInPattern_doesNotAllowItsSendersUnlessExplicitlyConfiguredByUser() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val patternsWithMellatDisabled = DefaultSmsPatterns.allDefaults.map { pattern ->
            if (pattern.id == DefaultSmsPatterns.mellatBank.id) {
                pattern.copy(isEnabled = false)
            } else {
                pattern
            }
        }

        // Case A: Mellat disabled and NOT in userSenders -> rejected without reading BODY
        val mellatRowA = TrackingSmsRow(
            id = 501L,
            address = "+982000333",
            body = DefaultSmsPatterns.mellatBank.sampleSms,
            timestampMillis = fixedTodayMillis
        )
        val repoA = SmsRepository(
            permissionChecker = { true },
            inboxSource = { onRow -> onRow(mellatRowA) },
            ioDispatcher = dispatcher
        )
        val resultA = repoA.readBankTransactionsResult(
            senders = emptyList(),
            patterns = patternsWithMellatDisabled
        )
        assertTrue(resultA is SmsReadResult.Success)
        assertTrue((resultA as SmsReadResult.Success).transactions.isEmpty())
        assertEquals(0, mellatRowA.bodyReadCount)

        // Case B: Mellat pattern disabled, BUT user explicitly configured "2000333" in Settings -> allowed
        val mellatRowB = TrackingSmsRow(
            id = 502L,
            address = "+982000333",
            body = DefaultSmsPatterns.mellatBank.sampleSms,
            timestampMillis = fixedTodayMillis
        )
        val repoB = SmsRepository(
            permissionChecker = { true },
            inboxSource = { onRow -> onRow(mellatRowB) },
            ioDispatcher = dispatcher
        )
        val resultB = repoB.readBankTransactionsResult(
            senders = listOf("2000333"),
            patterns = patternsWithMellatDisabled
        )
        assertTrue(resultB is SmsReadResult.Success)
        val txsB = (resultB as SmsReadResult.Success).transactions
        assertEquals(1, txsB.size)
        assertEquals(1, mellatRowB.bodyReadCount)
        assertEquals(245_000L, txsB.first().amountToman)
    }

    // 7. Missing or revoked READ_SMS permission never crashes and returns clear PermissionDenied state
    @Test
    fun missingOrRevokedReadSmsPermission_doesNotCrashAndReturnsPermissionDenied() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var inboxQueried = false
        val deniedRepo = SmsRepository(
            permissionChecker = { false },
            inboxSource = { _ -> inboxQueried = true },
            ioDispatcher = dispatcher
        )

        val snapshot = SensitivePreferencesSnapshot.initialDefault()
        val outcomeDenied = FinancialDataIntegrity.executeTransactionRefresh(
            snapshot = snapshot,
            filter = TransactionFilter(),
            smsRepository = deniedRepo,
            currentMonthRange = fixedMonthRange
        )
        assertEquals(FinancialDataIntegrity.TransactionRefreshOutcome.PermissionDenied, outcomeDenied)
        assertFalse("Inbox must not be queried when READ_SMS is missing", inboxQueried)

        // Mid-query SecurityException (permission revoked while querying) also fails safely without crash
        val revokedMidQueryRepo = SmsRepository(
            permissionChecker = { true },
            inboxSource = { _ -> throw SecurityException("READ_SMS revoked") },
            ioDispatcher = dispatcher
        )
        val outcomeRevoked = FinancialDataIntegrity.executeTransactionRefresh(
            snapshot = snapshot,
            filter = TransactionFilter(),
            smsRepository = revokedMidQueryRepo,
            currentMonthRange = fixedMonthRange
        )
        assertEquals(FinancialDataIntegrity.TransactionRefreshOutcome.PermissionDenied, outcomeRevoked)

        // Empty-state classifier presents SMS_PERMISSION_MISSING clearly to the user
        assertEquals(
            FinancialDataIntegrity.DashboardEmptyPresentation.SMS_PERMISSION_MISSING,
            FinancialDataIntegrity.classifyDashboardEmptyState(
                hasSmsPermission = false,
                smsProcessingBlocked = false,
                hasConfiguredSenders = true,
                filter = TransactionFilter.currentMonthDefault()
            )
        )
    }

    // 8. End-to-end refresh from Inbox builds allTransactions, filteredTransactions, and financial reports
    @Test
    fun refreshFromInbox_populatesAllTransactionsFilteredTransactionsAndFinancialReport() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ds = createDataStore("e2e_refresh_report")
        val cipher = TestCipher()
        val prefsRepo = PreferencesRepository(ds, cipher, Mutex())

        // User ignores transaction 604 (Melli 800,000 Toman outcome), has NO manual bank senders
        assertEquals(PreferenceWriteResult.Success, prefsRepo.saveIgnoredTransactionIds(setOf(604L)))
        val snapshot = prefsRepo.sensitivePreferencesSnapshot.first()

        val inboxRows = listOf(
            // Current month (1404/08/15): BluBank income +1,500,000 Toman, balance 4,250,000
            TrackingSmsRow(601L, "BluBank", DefaultSmsPatterns.bluBank.sampleSms, fixedTodayMillis),
            // Current month (1404/08/15): Mellat outcome -245,000 Toman, balance 1,832,000
            TrackingSmsRow(602L, "+982000333", DefaultSmsPatterns.mellatBank.sampleSms, fixedTodayMillis - 10_000L),
            // Previous month (1404/07/20): Saman income +3,500,000 Toman
            TrackingSmsRow(
                id = 603L,
                address = "+982000800",
                body = """
                    بانک سامان
                    واریز به حساب
                    مبلغ 35,000,000 ریال
                    مانده 61,200,000 ریال
                    1404/07/20 09:15
                """.trimIndent(),
                timestampMillis = fixedTodayMillis - 25L * 86_400_000L
            ),
            // Current month (1404/08/15): Melli outcome -800,000 Toman (IGNORED by user)
            TrackingSmsRow(604L, "BMI", DefaultSmsPatterns.melliBank.sampleSms, fixedTodayMillis - 20_000L),
            // Unauthorized personal SMS (must NOT be read)
            TrackingSmsRow(605L, "+989121112233", "پیام شخصی", fixedTodayMillis - 30_000L)
        )

        val smsRepo = SmsRepository(
            permissionChecker = { true },
            inboxSource = { onRow -> inboxRows.forEach(onRow) },
            ioDispatcher = dispatcher
        )

        val currentMonthFilter = TransactionFilter(
            fromDate = fixedMonthRange.first,
            toDate = fixedMonthRange.second
        )
        val outcome = FinancialDataIntegrity.executeTransactionRefresh(
            snapshot = snapshot,
            filter = currentMonthFilter,
            smsRepository = smsRepo,
            currentMonthRange = fixedMonthRange
        )

        assertTrue(outcome is FinancialDataIntegrity.TransactionRefreshOutcome.Loaded)
        val report = (outcome as FinancialDataIntegrity.TransactionRefreshOutcome.Loaded).report

        assertTrue(report.financialMetricsAvailable)
        assertEquals(4, report.allTransactions.size)
        assertEquals(3, report.filteredTransactions.size) // excludes 1404/07/20 Saman tx
        assertEquals(1, report.ignoredCountInFiltered)    // tx 604 is ignored
        assertEquals(1_500_000L, report.totalIncome)
        assertEquals(245_000L, report.totalOutcome)
        assertEquals(1_255_000L, report.netFlow)
        assertEquals(4_250_000L, report.latestBalance)
        assertEquals(245_000L, report.currentMonthOutcome)
        assertEquals(1, report.expenseBreakdown.size)
        assertEquals(245_000L, report.expenseBreakdown.first().amountToman)
        assertEquals(listOf("بانک سامان", "بانک ملت", "بانک ملی", "بلوبانک"), report.availableBanks)
        assertEquals(0, inboxRows.last().bodyReadCount)
    }

    // 9. BackgroundAlertProcessor matches SmsRepository's effective-senders behavior identically
    @Test
    fun backgroundAlertProcessor_usesIdenticalEffectiveSendersAllowlistForBuiltInCustomAndUnauthorized() = runTest {
        val ds = createDataStore("bg_processor_builtin_allowlist")
        val cipher = TestCipher()
        val prefsRepo = PreferencesRepository(ds, cipher, Mutex())

        // Enable alerts with 200,000 Toman threshold and ZERO manual bank senders
        assertEquals(SettingWriteResult.Success, prefsRepo.setSpendingAlertsEnabled(true))
        assertEquals(PreferenceWriteResult.Success, prefsRepo.saveSpendingAlertThresholds(listOf(200_000L)))

        // Case A: Unauthorized incoming SMS -> rejected BEFORE querying inbox
        var inboxReadCount = 0
        val posted = mutableListOf<Long>()
        val dispatcher = SpendingAlertNotificationDispatcher { payload ->
            posted.add(payload.thresholdToman)
            NotificationDispatchResult.Submitted
        }

        val unauthResult = BackgroundAlertProcessor.processIncomingMessages(
            incomingMessages = listOf(
                IncomingSmsMessage(
                    senderAddress = "+989123456789",
                    body = "برداشت 5,000,000 ریال",
                    timestampMillis = fixedTodayMillis
                )
            ),
            prefsRepository = prefsRepo,
            readInboxTransactions = { _, _ ->
                inboxReadCount++
                emptyList()
            },
            canPostNotifications = { true },
            dispatcher = dispatcher,
            todayProvider = { fixedToday },
            monthRangeProvider = { fixedMonthRange }
        )
        assertEquals(AlertCommitResult.NoOp, unauthResult)
        assertEquals(0, inboxReadCount)
        assertTrue(posted.isEmpty())

        // Case B: Built-in Bank Mellat incoming SMS (no manual senders!) -> accepted & triggers alert
        val mellatResult = BackgroundAlertProcessor.processIncomingMessages(
            incomingMessages = listOf(
                IncomingSmsMessage(
                    senderAddress = "+982000333",
                    body = DefaultSmsPatterns.mellatBank.sampleSms, // 245,000 Toman outcome > 200,000 threshold
                    timestampMillis = fixedTodayMillis
                )
            ),
            prefsRepository = prefsRepo,
            readInboxTransactions = { _, _ ->
                inboxReadCount++
                emptyList()
            },
            canPostNotifications = { true },
            dispatcher = dispatcher,
            todayProvider = { fixedToday },
            monthRangeProvider = { fixedMonthRange }
        )
        assertTrue("Expected Committed for built-in Mellat SMS, got $mellatResult", mellatResult is AlertCommitResult.Committed)
        assertEquals(1, inboxReadCount)
        assertEquals(listOf(200_000L), posted)

        // Case C: Disable Mellat built-in pattern -> Mellat SMS is now ignored before inbox read
        val patternsWithoutMellat = DefaultSmsPatterns.allDefaults.map {
            if (it.id == DefaultSmsPatterns.mellatBank.id) it.copy(isEnabled = false) else it
        }
        assertEquals(PreferenceWriteResult.Success, prefsRepo.saveSmsPatterns(patternsWithoutMellat))
        assertEquals(PreferenceWriteResult.Success, prefsRepo.saveSpendingAlertThresholds(listOf(200_000L, 100_000L)))

        val disabledResult = BackgroundAlertProcessor.processIncomingMessages(
            incomingMessages = listOf(
                IncomingSmsMessage(
                    senderAddress = "+982000333",
                    body = DefaultSmsPatterns.mellatBank.sampleSms,
                    timestampMillis = fixedTodayMillis
                )
            ),
            prefsRepository = prefsRepo,
            readInboxTransactions = { _, _ ->
                inboxReadCount++
                emptyList()
            },
            canPostNotifications = { true },
            dispatcher = dispatcher,
            todayProvider = { fixedToday },
            monthRangeProvider = { fixedMonthRange }
        )
        assertEquals(AlertCommitResult.NoOp, disabledResult)
        assertEquals(1, inboxReadCount) // NOT incremented!
        assertEquals(listOf(200_000L), posted)
    }

    // 10. Legacy plaintext migration preserves valid bankSenders and smsPatterns without emptying or locking them
    @Test
    fun legacyPlaintextMigration_preservesValidBankSendersAndSmsPatternsWithoutMakingThemEmptyOrUnavailable() = runTest {
        val ds = createDataStore("legacy_migration_preserve")
        val cipher = TestCipher()
        val json = Json { encodeDefaults = true }

        val legacySenders = listOf("+982000999", "CustomBank")
        val customPattern = SmsPattern(
            id = "custom_legacy",
            name = "بانک سفارشی قدیمی",
            bankDisplayName = "بانک سفارشی",
            senderKeywords = listOf("LegacyBank"),
            isBuiltIn = false,
            isEnabled = true
        )
        val legacyPatterns = listOf(customPattern) + DefaultSmsPatterns.allDefaults

        // Seed plaintext DataStore entries exactly as an older version would have written them
        ds.edit { prefs ->
            prefs[PreferencesRepository.Keys.BANK_SENDERS] = json.encodeToString(legacySenders)
            prefs[PreferencesRepository.Keys.SMS_PATTERNS] = json.encodeToString(legacyPatterns)
        }

        val repo = PreferencesRepository(ds, cipher, Mutex())

        // Even BEFORE migration finishes, snapshot reads legacy plaintext cleanly (not empty or Unavailable)
        val preMigration = repo.sensitivePreferencesSnapshot.first()
        val preSources = FinancialDataIntegrity.resolveSmsSources(preMigration)
        assertTrue(preSources is FinancialDataIntegrity.SmsSourceResolution.Ready)
        assertEquals(legacySenders, (preSources as FinancialDataIntegrity.SmsSourceResolution.Ready).bankSenders)
        assertEquals(legacyPatterns.size, preSources.smsPatterns.size)

        // Run atomic migration -> encrypted at rest, valid senders & patterns 100% preserved
        val migrationResult = repo.migrateLegacySensitivePrefsIfNeeded()
        assertEquals(MigrationResult.Migrated(2), migrationResult)

        val postMigration = repo.sensitivePreferencesSnapshot.first()
        assertFalse(postMigration.hasAnyUnavailable)
        val postSources = FinancialDataIntegrity.resolveSmsSources(postMigration)
        assertTrue(postSources is FinancialDataIntegrity.SmsSourceResolution.Ready)
        val ready = postSources as FinancialDataIntegrity.SmsSourceResolution.Ready
        assertEquals(legacySenders, ready.bankSenders)
        assertEquals(legacyPatterns.map { it.id }, ready.smsPatterns.map { it.id })

        val effective = SmsParser.buildEffectiveSenders(ready.bankSenders, ready.smsPatterns)
        assertTrue(SmsParser.isSenderAllowed("+982000999", effective))
        assertTrue(SmsParser.isSenderAllowed("LegacyBank", effective))
        assertTrue(SmsParser.isSenderAllowed("BluBank", effective))
        assertTrue(SmsParser.isSenderAllowed("+982000333", effective))
        assertTrue(SmsParser.isSenderAllowed("BMI", effective))
    }
}
