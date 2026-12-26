package com.ticketrush.migration

import com.ticketrush.TicketRushApplication
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.UUID

/**
 * 테스트마다 빈 데이터베이스를 새로 만들어 마이그레이션을 확인한다. 공용 테스트 DB의 스키마는 건드리지 않는다.
 * 데이터베이스를 만들 권한이 있는 계정이 필요하다 (docker compose와 CI의 postgres 이미지는 기본으로 갖고 있다).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class FlywayMigrationTest {
    @Autowired lateinit var admin: JdbcTemplate
    @Autowired lateinit var dataSourceProperties: DataSourceProperties

    private val database = "migration_${UUID.randomUUID().toString().replace("-", "")}"
    private lateinit var url: String
    private lateinit var jdbc: JdbcTemplate

    @BeforeEach
    fun createDatabase() {
        admin.execute("create database $database")
        url = dataSourceProperties.determineUrl().substringBefore('?').substringBeforeLast('/') + "/$database"
        jdbc = JdbcTemplate(
            DriverManagerDataSource(url, dataSourceProperties.determineUsername(), dataSourceProperties.determinePassword()),
        )
    }

    @AfterEach
    fun dropDatabase() {
        admin.execute("drop database if exists $database with (force)")
    }

    private fun flyway(target: String = "latest", baselineOnMigrate: Boolean = false): Flyway =
        Flyway.configure().dataSource(jdbc.dataSource).target(target).baselineOnMigrate(baselineOnMigrate).load()

    /** ddl-auto=update로 만들어 이력 테이블이 없는 기존 DB. 기준 마이그레이션이 그때의 스키마와 같다. */
    private fun legacySchema() {
        flyway(target = "1").migrate()
        jdbc.execute("drop table flyway_schema_history")
    }

    @Test
    fun `빈 데이터베이스에서 마이그레이션한 뒤 ddl-auto validate로 애플리케이션이 뜬다`() {
        SpringApplicationBuilder(TicketRushApplication::class.java)
            .web(WebApplicationType.NONE)
            .run("--spring.datasource.url=$url").use { context ->
                assertThat(context.environment.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate")
                assertThat(context.getBean(Flyway::class.java).info().pending()).isEmpty()
            }
    }

    @Test
    fun `이력이 없는 기존 데이터베이스는 baseline을 켜지 않으면 멈춘다`() {
        legacySchema()

        assertThatThrownBy { flyway().migrate() }.isInstanceOf(FlywayException::class.java)
    }

    @Test
    fun `기존 데이터베이스에 빠진 유니크 제약과 낡은 enum 제약을 채운다`() {
        legacySchema()
        jdbc.execute("alter table seats drop constraint uk_seats_position")
        jdbc.execute("alter table concerts drop constraint concerts_status_check")
        jdbc.execute("alter table concerts add constraint concerts_status_check check (status in ('SCHEDULED'))")
        insertSeat(number = 1)

        flyway(baselineOnMigrate = true).migrate()

        assertThat(jdbc.update("update concerts set status = 'ON_SALE'")).isEqualTo(1)
        assertThatThrownBy {
            jdbc.update("insert into seats (concert_id, section, seat_row, number, grade, price, status, version) select concert_id, section, seat_row, number, grade, price, status, 0 from seats")
        }.isInstanceOf(DataIntegrityViolationException::class.java)
    }

    @Test
    fun `중복 좌석이 있으면 행을 지우지 않고 이유를 알리며 멈춘다`() {
        legacySchema()
        jdbc.execute("alter table seats drop constraint uk_seats_position")
        insertSeat(number = 1)
        insertSeat(number = 1)

        assertThatThrownBy { flyway(baselineOnMigrate = true).migrate() }
            .isInstanceOf(FlywayException::class.java)
            .hasMessageContaining("seats (concert_id, section, seat_row, number)")

        assertThat(jdbc.queryForObject("select count(*) from seats", Long::class.java)).isEqualTo(2)
    }

    @Test
    fun `유니크 제약 다섯 개를 모두 채우고, 이름만 다른 제약은 또 만들지 않는다`() {
        legacySchema()
        uniqueConstraints().filterNot { it.startsWith("seats ") }.forEach {
            val (table, name) = it.split(" ")
            jdbc.execute("alter table $table drop constraint $name")
        }
        jdbc.execute("alter table seats rename constraint uk_seats_position to custom_name")
        insertSeat(number = 1)
        insertUser("a@example.com")
        repeat(2) { insertReservation(activeSeatId = null) } // 취소된 예약은 여러 개여도 중복이 아니다

        flyway(baselineOnMigrate = true).migrate()

        assertThat(uniqueConstraints()).containsExactlyInAnyOrder(
            "users uk6dotkott2kjsp8vw4d0m25fb7",
            "seats custom_name",
            "reservations ukgi8mid9hipo5uggcodlilnkga",
            "payments uke7qdxh4fch1yfisduker8j6w2",
            "payments uk_payments_user_idempotency",
        )
    }

    @Test
    fun `여러 테이블에 중복이 있으면 한 번에 모두 알린다`() {
        legacySchema()
        jdbc.execute("alter table users drop constraint uk6dotkott2kjsp8vw4d0m25fb7")
        jdbc.execute("alter table reservations drop constraint ukgi8mid9hipo5uggcodlilnkga")
        insertSeat(number = 1)
        repeat(2) { insertUser("a@example.com") }
        repeat(2) { insertReservation(activeSeatId = 1) }

        assertThatThrownBy { flyway(baselineOnMigrate = true).migrate() }
            .hasMessageContaining("users (email)")
            .hasMessageContaining("reservations (active_seat_id)")
    }

    @Test
    fun `선점과 진행 중인 결제가 있는 데이터베이스에 V5를 적용해도 기존 행은 고유 값 없이 그대로 남는다`() {
        flyway(target = "4").migrate()
        insertSeat(number = 1)
        insertUser("a@example.com")
        insertReservation(activeSeatId = null)
        jdbc.update("update seats set status = 'HELD', held_by_user_id = 1, hold_expires_at = now() + interval '5 minutes'")
        jdbc.update(
            "insert into payments (amount, idempotency_key, method, seat_id, status, user_id, reservation_id) " +
                "select 1000, 'k', 'FAKE_APPROVE', 1, 'PENDING', user_id, id from reservations",
        )

        flyway().migrate()

        assertThat(jdbc.queryForObject("select count(*) from seats where status = 'HELD' and held_by_user_id = 1 and hold_id is null", Long::class.java)).isEqualTo(1)
        assertThat(jdbc.queryForObject("select count(*) from payments where status = 'PENDING' and hold_id is null", Long::class.java)).isEqualTo(1)
    }

    private fun uniqueConstraints(): List<String> = jdbc.queryForList(
        "select conrelid::regclass || ' ' || conname from pg_constraint " +
            "where contype = 'u' and connamespace = 'public'::regnamespace and conrelid::regclass::text <> 'flyway_schema_history'",
        String::class.java,
    )

    private fun insertUser(email: String) {
        jdbc.update("insert into users (email, name, password, role) values (?, 'u', 'x', 'USER')", email)
    }

    private fun insertReservation(activeSeatId: Long?) {
        jdbc.update(
            "insert into reservations (user_id, seat_id, concert_id, status, active_seat_id) " +
                "select min(u.id), 1, 1, 'CONFIRMED', cast(? as bigint) from users u",
            activeSeatId,
        )
    }

    private fun insertSeat(number: Int) {
        jdbc.update(
            "insert into concerts (id, title, artist, venue, performed_at, ticket_open_at, status) " +
                "values (1, 't', 'a', 'v', now(), now(), 'SCHEDULED') on conflict (id) do nothing",
        )
        jdbc.update(
            "insert into seats (concert_id, section, seat_row, number, grade, price, status, version) " +
                "values (1, 'A', '1', ?, 'VIP', 1000, 'AVAILABLE', 0)",
            number,
        )
    }
}
