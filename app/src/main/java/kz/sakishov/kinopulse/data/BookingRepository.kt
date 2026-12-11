package kz.sakishov.kinopulse.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import kz.sakishov.kinopulse.domain.RefundRepository
import kz.sakishov.kinopulse.model.BookingResult
import kz.sakishov.kinopulse.model.KinoBooking
import kz.sakishov.kinopulse.model.RefundCandidate
import kz.sakishov.kinopulse.model.TicketPaymentStatus
import kz.sakishov.kinopulse.model.TicketType
import java.util.Locale
import java.util.UUID

/** Owns ticket persistence and the queries used by the viewer and cinema staff. */
class BookingRepository(private val database: KinoDatabase) : RefundRepository {
    fun bookedSeats(sessionId: Long): Set<String> = database.readableDatabase.rawQuery(
        "SELECT seats FROM bookings WHERE session_id=? AND payment_status<>?",
        arrayOf(sessionId.toString(), TicketPaymentStatus.DEMO_REFUNDED)
    ).use { cursor ->
        buildSet {
            while (cursor.moveToNext()) {
                cursor.getString(0).split(',').map(String::trim).filter(String::isNotEmpty).forEach(::add)
            }
        }
    }

    @Synchronized
    fun createBooking(
        userId: Long,
        sessionId: Long,
        requestedSeats: List<String>,
        paymentMethod: String,
        ticketType: TicketType = TicketType.ADULT,
        bookingCode: String? = null
    ): BookingResult {
        val normalized = requestedSeats.map { it.trim().uppercase(Locale.ROOT) }.distinct().sorted()
        if (normalized.isEmpty()) return BookingResult.Error("Выберите хотя бы одно место")
        if (paymentMethod !in DEMO_PAYMENT_METHODS) return BookingResult.Error("Выберите доступный способ оплаты")
        val session = database.session(sessionId) ?: return BookingResult.Error("Сеанс больше недоступен")
        val now = System.currentTimeMillis()
        if (session.startsAt <= now) return BookingResult.Error("Сеанс уже начался")
        val seatPattern = Regex("([A-H])([1-6])")
        val valid = normalized.all { seat ->
            val match = seatPattern.matchEntire(seat) ?: return@all false
            val row = match.groupValues[1].first() - 'A'
            val column = match.groupValues[2].toInt()
            row * SEATS_PER_ROW + column <= session.seatCount
        }
        if (!valid) return BookingResult.Error("Некорректный номер места")

        val db = database.writableDatabase
        db.beginTransaction()
        try {
            val occupied = bookedSeatsInTransaction(db, sessionId)
            if (normalized.any(occupied::contains)) return BookingResult.Error("Одно из мест уже занято. Обновите схему зала")
            val userExists = db.rawQuery("SELECT 1 FROM users WHERE id=? LIMIT 1", arrayOf(userId.toString())).use { it.moveToFirst() }
            if (!userExists) return BookingResult.Error("Аккаунт не найден. Войдите снова")
            val code = bookingCode ?: "KP-${UUID.randomUUID().toString().take(8).uppercase(Locale.ROOT)}"
            val values = ContentValues().apply {
                put("code", code)
                put("user_id", userId)
                put("session_id", sessionId)
                put("seats", normalized.joinToString(","))
                put("created_at", now)
                put("checked_in", 0)
                put("payment_method", paymentMethod)
                put("payment_status", TicketPaymentStatus.DEMO_PAID)
                putNull("refunded_at")
                put("ticket_type", ticketType.name)
            }
            db.insertOrThrow("bookings", null, values)
            db.setTransactionSuccessful()
            return BookingResult.Created(code, normalized, ticketType.priceFor(session.price) * normalized.size, ticketType)
        } catch (_: Exception) {
            return BookingResult.Error("Не удалось оформить бронь. Попробуйте ещё раз")
        } finally {
            db.endTransaction()
        }
    }

    fun viewerBookings(userId: Long): List<KinoBooking> = queryBookings(
        "WHERE b.user_id=? ORDER BY s.starts_at DESC", arrayOf(userId.toString())
    )

    fun allBookings(): List<KinoBooking> = queryBookings("ORDER BY s.starts_at DESC", null)

    @Synchronized
    fun markCheckedIn(codeInput: String): Boolean {
        val values = ContentValues().apply { put("checked_in", 1) }
        return database.writableDatabase.update(
            "bookings",
            values,
            "code=? AND checked_in=0 AND payment_status=? AND refunded_at IS NULL",
            arrayOf(codeInput.trim().uppercase(Locale.ROOT), TicketPaymentStatus.DEMO_PAID)
        ) == 1
    }

    fun bookingCount(): Int = database.readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM bookings WHERE payment_status<>?",
        arrayOf(TicketPaymentStatus.DEMO_REFUNDED)
    ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    fun visitedCount(userId: Long): Int = database.readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM bookings WHERE user_id=? AND checked_in=1 AND payment_status<>?",
        arrayOf(userId.toString(), TicketPaymentStatus.DEMO_REFUNDED)
    ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    override fun findRefundCandidate(viewerId: Long, bookingCode: String): RefundCandidate? = database.readableDatabase.rawQuery(
        """
            SELECT s.starts_at,b.seats,s.price,b.checked_in,b.payment_status,b.refunded_at,b.ticket_type
            FROM bookings b JOIN sessions s ON s.id=b.session_id
            WHERE b.user_id=? AND b.code=? LIMIT 1
        """.trimIndent(),
        arrayOf(viewerId.toString(), bookingCode)
    ).use { cursor ->
        if (!cursor.moveToFirst()) return null
        val seatCount = cursor.getString(1).split(',').count(String::isNotBlank)
        val ticketType = TicketType.fromStoredValue(cursor.getString(6))
        RefundCandidate(
            startsAt = cursor.getLong(0),
            totalPrice = ticketType.priceFor(cursor.getInt(2)) * seatCount,
            checkedIn = cursor.getInt(3) == 1,
            paymentStatus = cursor.getString(4),
            refundedAt = if (cursor.isNull(5)) null else cursor.getLong(5)
        )
    }

    @Synchronized
    override fun markRefunded(viewerId: Long, bookingCode: String, refundedAt: Long): Boolean {
        val values = ContentValues().apply {
            put("payment_status", TicketPaymentStatus.DEMO_REFUNDED)
            put("refunded_at", refundedAt)
        }
        return database.writableDatabase.update(
            "bookings",
            values,
            "code=? AND user_id=? AND payment_status=? AND checked_in=0 AND refunded_at IS NULL " +
                "AND session_id IN (SELECT id FROM sessions WHERE starts_at>?)",
            arrayOf(bookingCode, viewerId.toString(), TicketPaymentStatus.DEMO_PAID, refundedAt.toString())
        ) == 1
    }

    private fun bookedSeatsInTransaction(db: SQLiteDatabase, sessionId: Long): Set<String> = db.rawQuery(
        "SELECT seats FROM bookings WHERE session_id=? AND payment_status<>?",
        arrayOf(sessionId.toString(), TicketPaymentStatus.DEMO_REFUNDED)
    ).use { cursor ->
        buildSet {
            while (cursor.moveToNext()) {
                cursor.getString(0).split(',').map(String::trim).filter(String::isNotEmpty).forEach(::add)
            }
        }
    }

    private fun queryBookings(whereAndOrder: String, args: Array<String>?): List<KinoBooking> {
        val sql = """
            SELECT b.code,u.name,m.title,s.cinema,s.hall,s.starts_at,b.seats,s.price,b.checked_in,
                   b.payment_method,b.payment_status,b.refunded_at,b.ticket_type
            FROM bookings b
            JOIN users u ON u.id=b.user_id
            JOIN sessions s ON s.id=b.session_id
            JOIN movies m ON m.id=s.movie_id
            $whereAndOrder
        """.trimIndent()
        return database.readableDatabase.rawQuery(sql, args).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val seats = cursor.getString(6).split(',').map(String::trim).filter(String::isNotEmpty)
                    val ticketType = TicketType.fromStoredValue(cursor.getString(12))
                    add(KinoBooking(
                        code = cursor.getString(0),
                        viewerName = cursor.getString(1),
                        movieTitle = cursor.getString(2),
                        cinema = cursor.getString(3),
                        hall = cursor.getString(4),
                        startsAt = cursor.getLong(5),
                        seatNames = seats,
                        totalPrice = ticketType.priceFor(cursor.getInt(7)) * seats.size,
                        checkedIn = cursor.getInt(8) == 1,
                        paymentMethod = cursor.getString(9),
                        paymentStatus = cursor.getString(10),
                        refundedAt = if (cursor.isNull(11)) null else cursor.getLong(11),
                        ticketType = ticketType
                    ))
                }
            }
        }
    }

    companion object {
        private const val SEATS_PER_ROW = 6
        private val DEMO_PAYMENT_METHODS = setOf(KinoDatabase.METHOD_KASPI_DEMO, KinoDatabase.METHOD_CARD_DEMO)
    }
}
