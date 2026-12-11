package kz.sakishov.kinopulse.model

enum class AccountRole { VIEWER, STAFF }

data class KinoUser(
    val id: Long,
    val name: String,
    val email: String,
    val role: AccountRole,
    val firebaseUid: String? = null
)

data class KinoMovie(
    val id: Long,
    val title: String,
    val genre: String,
    val durationMinutes: Int,
    val ageRating: String,
    val description: String,
    val posterColor: Int,
    val posterPath: String
)

data class KinoSession(
    val id: Long,
    val movieId: Long,
    val movieTitle: String,
    val cinema: String,
    val hall: String,
    val startsAt: Long,
    val price: Int,
    val seatCount: Int,
    val firebaseId: String? = null
)

data class KinoBooking(
    val code: String,
    val viewerName: String,
    val movieTitle: String,
    val cinema: String,
    val hall: String,
    val startsAt: Long,
    val seatNames: List<String>,
    val totalPrice: Int,
    val checkedIn: Boolean,
    val paymentMethod: String,
    val paymentStatus: String,
    val refundedAt: Long?,
    val ticketType: TicketType = TicketType.ADULT
)

data class RefundCandidate(
    val startsAt: Long,
    val totalPrice: Int,
    val checkedIn: Boolean,
    val paymentStatus: String,
    val refundedAt: Long?
)

object TicketPaymentStatus {
    const val DEMO_PAID = "Оплачено · демо"
    const val DEMO_REFUNDED = "Возврат оформлен · демо"
}

enum class TicketType(
    val title: String,
    val priceNumerator: Int,
    val priceDenominator: Int
) {
    ADULT("Взрослый", 1, 1),
    STUDENT("Студенческий", 3, 4),
    CHILD("Детский", 1, 2);

    fun priceFor(basePrice: Int): Int =
        ((basePrice.toLong() * priceNumerator + priceDenominator / 2) / priceDenominator).toInt()

    companion object {
        fun fromStoredValue(value: String?): TicketType =
            entries.firstOrNull { it.name == value } ?: ADULT
    }
}

sealed class RegistrationResult {
    data class Created(val user: KinoUser) : RegistrationResult()
    data class Error(val message: String) : RegistrationResult()
}

sealed class BookingResult {
    data class Created(
        val code: String,
        val seats: List<String>,
        val total: Int,
        val ticketType: TicketType = TicketType.ADULT
    ) : BookingResult()
    data class Error(val message: String) : BookingResult()
}

sealed class RefundResult {
    data class Refunded(val amount: Int, val refundedAt: Long) : RefundResult()
    data class Error(val message: String) : RefundResult()
}
