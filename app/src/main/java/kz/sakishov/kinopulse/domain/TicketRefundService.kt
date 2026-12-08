package kz.sakishov.kinopulse.domain

import kz.sakishov.kinopulse.model.RefundResult
import kz.sakishov.kinopulse.model.TicketPaymentStatus
import java.util.Locale

/** Applies the refund rules before asking the repository to persist a refund. */
class TicketRefundService(
    private val bookings: RefundRepository,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    fun refund(viewerId: Long, codeInput: String): RefundResult {
        val code = codeInput.trim().uppercase(Locale.ROOT)
        if (code.isBlank()) return RefundResult.Error("Не указан код билета")

        val booking = bookings.findRefundCandidate(viewerId, code)
            ?: return RefundResult.Error("Билет не найден в этом аккаунте")
        if (booking.paymentStatus == TicketPaymentStatus.DEMO_REFUNDED || booking.refundedAt != null) {
            return RefundResult.Error("Возврат по этому билету уже оформлен")
        }
        if (booking.paymentStatus != TicketPaymentStatus.DEMO_PAID) {
            return RefundResult.Error("Для этого билета нет подтверждённой оплаты")
        }
        if (booking.checkedIn) return RefundResult.Error("Нельзя вернуть билет после отметки о входе")

        val now = clock()
        if (booking.startsAt <= now) return RefundResult.Error("Возврат доступен только до начала сеанса")
        if (!bookings.markRefunded(viewerId, code, now)) {
            return RefundResult.Error("Состояние билета изменилось. Обновите список билетов")
        }
        return RefundResult.Refunded(booking.totalPrice, now)
    }
}
