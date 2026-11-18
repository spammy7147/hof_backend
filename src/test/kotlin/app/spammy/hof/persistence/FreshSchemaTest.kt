package app.spammy.hof.persistence

import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.flywaydb.core.Flyway
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

/** 빈 PostgreSQL 호환 H2 DB에 단일 Flyway 기준 스키마를 만들고 JPA 검증 결과를 직접 확인한다. */
@SpringBootTest
@ActiveProfiles("test")
class FreshSchemaTest {
    @Autowired
    private lateinit var dataSource: DataSource

    @Autowired
    private lateinit var flyway: Flyway

    @Test
    fun createsOnlyTheNormalizedApplicationTablesAndColumns() {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "select setting_value from information_schema.settings where setting_name = 'MODE'",
                ).use { rows ->
                    assertTrue(rows.next())
                    assertEquals("PostgreSQL", rows.getString(1))
                }
            }

            FreshSchemaContract.assertColumns(connection.metaData)
        }
    }

    @Test
    fun createsExactKeysIndexesAndChecksWithLifecycleDeleteActions() {
        dataSource.connection.use(FreshSchemaContract::assertRelationalContracts)
    }

    @Test
    fun appliesBaselineAndOrderedPresetUpgrade() {
        assertEquals(
            listOf(
                "1" to "initialize schema",
                "2" to "order party presets",
                "3" to "add automation work sessions",
                "4" to "prepare captcha on demand",
                "5" to "track character detail sync",
                "6" to "learn shared battle cooldowns",
                "7" to "add automation wait reason",
                "8" to "observe latest hof status",
                "9" to "reconcile ambiguous automation actions",
                "10" to "stabilize quest identity",
                "11" to "remove typed action schema version",
                "12" to "add party preset folders",
                "13" to "add town location cache",
                "14" to "add town catalog and jobs",
                "15" to "add auction observations",
                "16" to "add app releases",
                "17" to "expand automation types",
                "18" to "add automation decision history",
                "19" to "add automation drain state",
                "20" to "keep automation retryable",
                "21" to "add fishing automation maps",
                "22" to "add home quest automation",
                "23" to "stabilize character identity",
                "24" to "add character section snapshots",
                "25" to "checkpoint character sync jobs",
                "26" to "add character points",
                "27" to "add character operation jobs",
                "28" to "add character candidate quantity",
                "29" to "observe character roster",
                "30" to "deepen raid cycle module",
                "31" to "persist raid hold messages",
                "32" to "persist raid battle recovery",
                "33" to "add automation action convergence",
                "34" to "harden convergence and persist shadow",
                "35" to "persist raid battle safety gate",
                "36" to "add typed automation wait diagnostics",
                "37" to "persist raid cooldown evidence",
                "38" to "bound legacy action reconciliation",
                "39" to "enforce single automation work owner",
                "40" to "schedule legacy yielded automation work",
                "41" to "release obsolete raid suppressions",
                "42" to "allow raid registration recovery states",
                "43" to "allow multiple map automation entries",
                "44" to "own map groups by account",
                "45" to "snapshot automation entry names",
                "46" to "add battle map minimum remaining time",
                "47" to "add captcha pass maintenance",
                "48" to "add account auth execution lifecycle",
                "49" to "classify captcha challenges",
                "50" to "allow automation loop interval",
                "51" to "add automation decision diagnostics",
                "52" to "track character operation recovery",
                "53" to "persist character recovery originals",
                "54" to "preserve character operation automation intent",
                "55" to "support character recovery review",
                "56" to "preserve equipment dependent pattern conditions",
                "57" to "persist captcha automation resume",
                "58" to "preserve direct action responses",
                "59" to "reserve automation history sequence",
                "60" to "preserve union rotation result order",
                "61" to "bind adventure work to prepared execution",
                "62" to "restore shadow convergence checkpoints",
                "63" to "archive defeated battle html",
                "64" to "archive battle detail pages",
                "65" to "bulk character deep sync",
                "66" to "add colosseum automation",
                "67" to "add automation presets",
                "68" to "version automation presets",
                "69" to "schedule randomized pass authentication",
            ),
            flyway.info().applied().map { migration -> migration.version.toString() to migration.description },
        )

        val migrationNames =
            MIGRATION_DIRECTORY.toFile().listFiles()
                .orEmpty()
                .filter { file -> file.isFile && file.extension == "sql" }
                .map { file -> file.name }
                .sorted()
        assertEquals(
            listOf(
                "V10__stabilize_quest_identity.sql",
                "V11__remove_typed_action_schema_version.sql",
                "V12__add_party_preset_folders.sql",
                "V13__add_town_location_cache.sql",
                "V14__add_town_catalog_and_jobs.sql",
                "V15__add_auction_observations.sql",
                "V16__add_app_releases.sql",
                "V17__expand_automation_types.sql",
                "V18__add_automation_decision_history.sql",
                "V19__add_automation_drain_state.sql",
                "V1__initialize_schema.sql",
                "V20__keep_automation_retryable.sql",
                "V21__add_fishing_automation_maps.sql",
                "V22__add_home_quest_automation.sql",
                "V23__stabilize_character_identity.sql",
                "V24__add_character_section_snapshots.sql",
                "V25__checkpoint_character_sync_jobs.sql",
                "V26__add_character_points.sql",
                "V27__add_character_operation_jobs.sql",
                "V28__add_character_candidate_quantity.sql",
                "V29__observe_character_roster.sql",
                "V2__order_party_presets.sql",
                "V30__deepen_raid_cycle_module.sql",
                "V31__persist_raid_hold_messages.sql",
                "V32__persist_raid_battle_recovery.sql",
                "V33__add_automation_action_convergence.sql",
                "V34__harden_convergence_and_persist_shadow.sql",
                "V35__persist_raid_battle_safety_gate.sql",
                "V36__add_typed_automation_wait_diagnostics.sql",
                "V37__persist_raid_cooldown_evidence.sql",
                "V38__bound_legacy_action_reconciliation.sql",
                "V39__enforce_single_automation_work_owner.sql",
                "V3__add_automation_work_sessions.sql",
                "V40__schedule_legacy_yielded_automation_work.sql",
                "V41__release_obsolete_raid_suppressions.sql",
                "V42__allow_raid_registration_recovery_states.sql",
                "V43__allow_multiple_map_automation_entries.sql",
                "V44__own_map_groups_by_account.sql",
                "V45__snapshot_automation_entry_names.sql",
                "V46__add_battle_map_minimum_remaining_time.sql",
                "V47__add_captcha_pass_maintenance.sql",
                "V48__add_account_auth_execution_lifecycle.sql",
                "V49__classify_captcha_challenges.sql",
                "V4__prepare_captcha_on_demand.sql",
                "V50__allow_automation_loop_interval.sql",
                "V51__add_automation_decision_diagnostics.sql",
                "V52__track_character_operation_recovery.sql",
                "V53__persist_character_recovery_originals.sql",
                "V54__preserve_character_operation_automation_intent.sql",
                "V55__support_character_recovery_review.sql",
                "V56__preserve_equipment_dependent_pattern_conditions.sql",
                "V57__persist_captcha_automation_resume.sql",
                "V58__preserve_direct_action_responses.sql",
                "V59__reserve_automation_history_sequence.sql",
                "V5__track_character_detail_sync.sql",
                "V60__preserve_union_rotation_result_order.sql",
                "V61__bind_adventure_work_to_prepared_execution.sql",
                "V62__restore_shadow_convergence_checkpoints.sql",
                "V63__archive_defeated_battle_html.sql",
                "V64__archive_battle_detail_pages.sql",
                "V65__bulk_character_deep_sync.sql",
                "V66__add_colosseum_automation.sql",
                "V67__add_automation_presets.sql",
                "V68__version_automation_presets.sql",
                "V69__schedule_randomized_pass_authentication.sql",
                "V6__learn_shared_battle_cooldowns.sql",
                "V7__add_automation_wait_reason.sql",
                "V8__observe_latest_hof_status.sql",
                "V9__reconcile_ambiguous_automation_actions.sql",
            ),
            migrationNames,
        )

        dataSource.connection.use { connection ->
            LEGACY_AUTOMATION_TABLES.forEach { table ->
                assertFalse(connection.tableExists(table), "legacy table still exists: $table")
            }
            assertFalse(connection.columnExists("captcha_challenges", "automation_action_run_id"))
            assertTrue(connection.columnExists("party_presets", "display_order"))
            assertTrue(connection.tableExists("party_preset_folders"))
            assertTrue(connection.columnExists("party_presets", "folder_id"))
            assertTrue(connection.columnExists("captcha_challenges", "preparation_version"))
            assertTrue(connection.columnExists("typed_automation_action_runs", "reconciliation_observation_count"))
            assertTrue(connection.columnExists("typed_automation_action_runs", "reconciliation_first_pending_at"))
            assertTrue(connection.columnExists("automation_work_sessions", "running_slot"))
            assertTrue(connection.columnExists("characters", "detail_synced_at"))
            assertTrue(connection.tableExists("character_operation_jobs"))
            assertTrue(connection.columnExists("battle_maps", "shares_minute_cooldown"))
            assertTrue(connection.columnExists("quest_automation_selections", "display_code"))
            assertTrue(connection.columnExists("quest_automation_selections", "quest_name"))
            assertTrue(connection.tableExists("town_feature_locations"))
            assertTrue(connection.tableExists("shop_catalog_item"))
            assertTrue(connection.tableExists("town_global_job_lease"))
            assertTrue(connection.tableExists("auction_observation"))
            assertTrue(connection.tableExists("app_releases"))
            connection.createStatement().use { statement ->
                statement.executeQuery("select count(*) from town_feature_locations").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(33L, rows.getLong(1))
                }
            }
        }
    }

    @Test
    fun `단일 작업 삭제는 전체 동기화 이력을 보존하고 계정 삭제는 함께 정리한다`() {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                fun insert(sql: String): Long = connection.prepareStatement(sql, java.sql.Statement.RETURN_GENERATED_KEYS).use { statement ->
                    statement.executeUpdate()
                    statement.generatedKeys.use { rows -> assertTrue(rows.next()); rows.getLong(1) }
                }
                val accountId = insert("insert into hof_accounts(login_id,encrypted_password,created_at) values('schema-${UUID.randomUUID()}','fixture',current_timestamp)")
                val characterId = insert("insert into characters(account_id,current_hof_character_id,name,job,pattern_slot_count,updated_at) values($accountId,'schema-character','검증','전사',0,current_timestamp)")
                val operationId = insert("insert into character_operation_jobs(account_id,operation_type,status,target_character_id,started_at,updated_at) values($accountId,'DEEP_SYNC','COMPLETED',$characterId,current_timestamp,current_timestamp)")
                val syncId = insert("insert into character_sync_jobs(account_id,status,roster_count,synced_count,started_at,current_operation_job_id) values($accountId,'COMPLETED',0,0,current_timestamp,$operationId)")
                connection.createStatement().use { statement ->
                    statement.executeUpdate("delete from character_operation_jobs where id=$operationId")
                    statement.executeQuery("select sync_mode,current_operation_job_id from character_sync_jobs where id=$syncId").use { rows ->
                        assertTrue(rows.next())
                        assertEquals("DETAIL", rows.getString(1))
                        kotlin.test.assertNull(rows.getObject(2))
                    }
                    statement.executeUpdate("delete from hof_accounts where id=$accountId")
                    statement.executeQuery("select count(*) from character_sync_jobs where id=$syncId").use { rows ->
                        assertTrue(rows.next())
                        assertEquals(0, rows.getInt(1))
                    }
                }
            } finally {
                connection.rollback()
            }
        }
    }

    companion object {
        private val databaseName = "fresh_schema_${UUID.randomUUID().toString().replace("-", "")}"
        private val MIGRATION_DIRECTORY = java.nio.file.Path.of("src/main/resources/db/migration")
        private val LEGACY_AUTOMATION_TABLES = listOf(
            "automation_profiles",
            "automation_profile_maps",
            "automation_jobs",
            "automation_module_configs",
            "automation_module_legacy_settings",
            "automation_module_maps",
            "automation_module_quests",
            "automation_module_quest_maps",
            "automation_action_runs",
        )

        @JvmStatic
        @DynamicPropertySource
        fun freshDatabase(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") {
                "jdbc:h2:mem:$databaseName;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;" +
                    "DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"
            }
            registry.add("spring.jpa.hibernate.ddl-auto") { "validate" }
            registry.add("spring.flyway.enabled") { "true" }
        }
    }
}

private fun Connection.tableExists(table: String): Boolean =
    metaData.getTables(null, null, table, arrayOf("TABLE")).use { rows -> rows.next() }

private fun Connection.columnExists(
    table: String,
    column: String,
): Boolean = metaData.getColumns(null, null, table, column).use { rows -> rows.next() }
