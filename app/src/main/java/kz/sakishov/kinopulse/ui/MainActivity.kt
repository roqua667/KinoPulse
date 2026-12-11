package kz.sakishov.kinopulse.ui

import android.app.Activity
import android.app.AlertDialog
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Build
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.WriterException
import com.google.zxing.qrcode.QRCodeWriter
import kz.sakishov.kinopulse.data.BookingRepository
import kz.sakishov.kinopulse.data.FirebaseGateway
import kz.sakishov.kinopulse.data.KinoDatabase
import kz.sakishov.kinopulse.domain.TicketRefundService
import kz.sakishov.kinopulse.model.*
import kz.sakishov.kinopulse.notifications.KinoNotifications
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private sealed class AppRoute {
    data object Login : AppRoute()
    data object Register : AppRoute()
    data object ViewerHome : AppRoute()
    data object ViewerTickets : AppRoute()
    data object ViewerPassport : AppRoute()
    data object ViewerProfile : AppRoute()
    data object StaffHome : AppRoute()
    data object StaffSessions : AppRoute()
    data object StaffBookings : AppRoute()
    data object StaffProfile : AppRoute()
    data object About : AppRoute()
    data class MovieDetails(val movieId: Long) : AppRoute()
    data class SessionSeats(val sessionId: Long) : AppRoute()
    data class Payment(val sessionId: Long, val seats: List<String>, val ticketType: TicketType) : AppRoute()
    data class BookingConfirmed(
        val code: String,
        val seats: List<String>,
        val total: Int,
        val paymentMethod: String,
        val ticketType: TicketType
    ) : AppRoute()
}

class MainActivity : Activity() {
    private lateinit var database: KinoDatabase
    private lateinit var bookingRepository: BookingRepository
    private lateinit var firebaseGateway: FirebaseGateway
    private lateinit var refundService: TicketRefundService
    private val preferences by lazy { getSharedPreferences("kinopulse_session", MODE_PRIVATE) }
    private var currentUser: KinoUser? = null
    private var route: AppRoute = AppRoute.Login
    private val routeHistory = mutableListOf<AppRoute>()
    private val selectedSeats = linkedSetOf<String>()
    private var selectedTicketType = TicketType.ADULT
    private var posterLoader: MoviePosterLoader? = null
    private var bookingSearch = ""
    private var selectedPaymentMethod = KinoDatabase.METHOD_KASPI_DEMO
    private var lastCloudBookingSyncAt = 0L
    private var cloudBookingSyncInProgress = false
    private val cloudSeatSyncInFlight = mutableSetOf<Long>()
    private val remoteReservedSeats = mutableMapOf<Long, Set<String>>()
    private var cloudSessionSyncInFlight = false
    private var pendingNotification: Pair<String, String>? = null

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = C.BG
        window.navigationBarColor = C.BG
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        database = KinoDatabase(this)
        bookingRepository = BookingRepository(database)
        firebaseGateway = FirebaseGateway(applicationContext, database)
        KinoNotifications.createChannel(this)
        refundService = TicketRefundService(bookingRepository)
        val savedUserId = preferences.getLong(KEY_USER_ID, -1L)
        if (savedUserId > 0L) {
            currentUser = database.userById(savedUserId)
            if (currentUser == null) preferences.edit().remove(KEY_USER_ID).apply()
        }
        route = when {
            currentUser?.role == AccountRole.STAFF -> AppRoute.StaffHome
            currentUser?.role == AccountRole.VIEWER -> AppRoute.ViewerHome
            else -> AppRoute.Login
        }
        render()
        if (currentUser?.firebaseUid != null && firebaseGateway.isConfigured) {
            ensureNotificationPermission()
            firebaseGateway.subscribeToCinemaUpdates()
            firebaseGateway.refreshMessagingToken()
            syncBookingsFromCloud(force = true)
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (popRoute()) {
            render()
        } else if (route != AppRoute.Login) {
            signOut()
        } else {
            finish()
        }
    }

    override fun onDestroy() {
        posterLoader?.close()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_EXPORT_DATABASE || resultCode != RESULT_OK) return
        val destination = data?.data ?: return
        try {
            database.close()
            val source = getDatabasePath(KinoDatabase.DB_FILE_NAME)
            if (!source.exists()) return toast("Локальная база пока не создана")
            val output = contentResolver.openOutputStream(destination) ?: return toast("Не удалось открыть выбранный файл")
            output.use { target -> source.inputStream().use { input -> input.copyTo(target) } }
            toast("SQLite база сохранена. Её можно открыть в SQLiteStudio или DB Browser for SQLite")
        } catch (e: Exception) {
            toast("Не удалось экспортировать базу: ${e.localizedMessage ?: "ошибка файла"}")
        }
    }

    private fun navigate(destination: AppRoute) {
        routeHistory.add(route)
        route = destination
        render()
    }

    private fun render() {
        when (val current = route) {
            AppRoute.Login -> renderLogin()
            AppRoute.Register -> renderRegister()
            AppRoute.ViewerHome -> renderViewerHome()
            AppRoute.ViewerTickets -> renderViewerTickets()
            AppRoute.ViewerPassport -> renderViewerPassport()
            AppRoute.ViewerProfile -> renderViewerProfile()
            AppRoute.StaffHome -> renderStaffHome()
            AppRoute.StaffSessions -> renderStaffSessions()
            AppRoute.StaffBookings -> renderStaffBookings()
            AppRoute.StaffProfile -> renderStaffProfile()
            AppRoute.About -> renderAbout()
            is AppRoute.MovieDetails -> renderMovieDetails(current.movieId)
            is AppRoute.SessionSeats -> renderSessionSeats(current.sessionId)
            is AppRoute.Payment -> renderPayment(current.sessionId, current.seats, current.ticketType)
            is AppRoute.BookingConfirmed -> renderBookingConfirmed(current)
        }
    }

    private fun renderLogin() {
        val page = plainPage()
        page.addView(brandMark(), lp(width = MATCH, height = dp(78), bottom = 8))
        page.addView(label("КиноПульс", 32, C.TEXT, bold = true), lp(bottom = 6))
        page.addView(label("Твой вечер начинается здесь", 16, C.MUTED), lp(bottom = 26))
        val loginEmail = input("Электронная почта", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val loginPassword = input("Пароль", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        page.addView(loginEmail, lp(bottom = 12))
        page.addView(loginPassword, lp(bottom = 16))
        page.addView(actionButton("Войти", C.ACCENT) {
            val email = loginEmail.text.toString().trim()
            val password = loginPassword.text.toString()
            if (firebaseGateway.isConfigured && !email.equals(KinoDatabase.DEMO_STAFF_EMAIL, ignoreCase = true)) {
                firebaseGateway.signIn(email, password) { result -> runOnUiThread {
                    result.fold(
                        onSuccess = ::enter,
                        onFailure = { toast(firebaseError(it)) }
                    )
                } }
            } else {
                val user = database.signIn(email, password)
                if (user == null) toast("Не удалось войти. Проверьте данные") else enter(user)
            }
        }, lp(height = dp(52), bottom = 12))
        page.addView(actionButton("Создать аккаунт зрителя", C.SURFACE_2) { navigate(AppRoute.Register) }, lp(height = dp(50), bottom = 22))

        val demoCard = card()
        demoCard.addView(label("ТЕСТОВЫЙ АККАУНТ КИНОТЕАТРА", 12, C.ACCENT, bold = true), lp(bottom = 9))
        demoCard.addView(label("Логин: ${KinoDatabase.DEMO_STAFF_EMAIL}", 14, C.TEXT), lp(bottom = 5))
        demoCard.addView(label("Пароль: ${KinoDatabase.DEMO_STAFF_PASSWORD}", 14, C.TEXT), lp(bottom = 13))
        demoCard.addView(actionButton("Открыть панель сотрудника", C.SURFACE_3) {
            val user = database.signIn(KinoDatabase.DEMO_STAFF_EMAIL, KinoDatabase.DEMO_STAFF_PASSWORD)
            if (user == null || user.role != AccountRole.STAFF) toast("Тестовый профиль не найден") else enter(user)
        }, lp(height = dp(48)))
        page.addView(demoCard, lp(bottom = 18))
        page.addView(label(if (firebaseGateway.isConfigured) "Firebase подключён · демо-профиль остаётся локальным" else "Локальный режим · для облака добавьте google-services.json", 12, C.MUTED, gravity = Gravity.CENTER), lp(bottom = 8))
        setContentView(pageRoot(page))
    }

    private fun renderRegister() {
        val page = plainPage()
        page.addView(topLine("Назад", "Регистрация") { goBack() }, lp(bottom = 20))
        page.addView(label("Создай аккаунт", 27, C.TEXT, true), lp(bottom = 7))
        page.addView(label("Регистрация открывает профиль зрителя. Доступ сотрудника выдаётся отдельно.", 14, C.MUTED), lp(bottom = 22))
        val name = input("Имя", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS)
        val email = input("Электронная почта", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val password = input("Пароль (не менее 8 символов)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        page.addView(name, lp(bottom = 12))
        page.addView(email, lp(bottom = 12))
        page.addView(password, lp(bottom = 16))
        page.addView(actionButton("Зарегистрироваться", C.ACCENT) {
            if (firebaseGateway.isConfigured) {
                firebaseGateway.register(name.text.toString(), email.text.toString(), password.text.toString()) { result -> runOnUiThread {
                    result.fold(::enter, { toast(firebaseError(it)) })
                } }
            } else {
                when (val result = database.registerViewer(name.text.toString(), email.text.toString(), password.text.toString())) {
                    is RegistrationResult.Created -> enter(result.user)
                    is RegistrationResult.Error -> toast(result.message)
                }
            }
        }, lp(height = dp(52), bottom = 12))
        page.addView(actionButton("У меня уже есть аккаунт", C.SURFACE_2) { goBack() }, lp(height = dp(48)))
        setContentView(pageRoot(page))
    }

    private fun renderViewerHome() {
        val (root, page) = scaffold("КиноПульс", "Афиша · Алматы", AppRoute.ViewerHome)
        val name = currentUser?.name?.substringBefore(' ') ?: "зритель"
        page.addView(label("Привет, $name!", 25, C.TEXT, true), lp(bottom = 7, top = 3))
        page.addView(label("Найди историю для своего вечера", 14, C.MUTED), lp(bottom = 17))

        val hero = card(C.ACCENT, radius = 22)
        hero.addView(label("КИНОМАРШРУТ НЕДЕЛИ", 11, 0xFFFFE8E2.toInt(), true), lp(bottom = 8))
        hero.addView(label("Классика большого экрана", 21, Color.WHITE, true), lp(bottom = 7))
        hero.addView(label("6 культовых фильмов · собери коллекцию", 13, Color.WHITE), lp(bottom = 12))
        hero.addView(actionButton("Открыть маршрут  →", C.DARK_ACCENT) { navigate(AppRoute.ViewerPassport) }, lp(height = dp(42)))
        page.addView(hero, lp(bottom = 22))
        page.addView(sectionTitle("Сейчас в прокате", "${database.movies().size} фильмов"), lp(bottom = 10))
        database.movies().forEach { movie -> page.addView(movieCard(movie) { navigate(AppRoute.MovieDetails(movie.id)) }, lp(bottom = 12)) }
        setContentView(root)
    }

    private fun renderViewerTickets() {
        syncBookingsFromCloud()
        val (root, page) = scaffold("Мои билеты", "Брони и история посещений", AppRoute.ViewerTickets)
        val user = currentUser ?: return showLogin()
        val bookings = bookingRepository.viewerBookings(user.id)
        page.addView(label("Билеты и бронирования", 23, C.TEXT, true), lp(bottom = 6))
        page.addView(label("Покажи код сотруднику при входе в зал.", 14, C.MUTED), lp(bottom = 18))
        if (bookings.isEmpty()) {
            emptyState(page, "Билетов пока нет", "Выбери фильм и забронируй места, чтобы добавить первый билет.", "Смотреть афишу") { selectTab(AppRoute.ViewerHome) }
        } else {
            bookings.forEach { booking -> page.addView(ticketCard(booking), lp(bottom = 12)) }
        }
        setContentView(root)
    }

    private fun renderViewerPassport() {
        val (root, page) = scaffold("Кинопаспорт", "Твои просмотры превращаются в маршрут", AppRoute.ViewerPassport)
        val count = currentUser?.let { bookingRepository.visitedCount(it.id) } ?: 0
        val hero = card(C.SURFACE_2, radius = 22)
        hero.addView(label("ТВОЙ КИНОПРОФИЛЬ", 11, C.ACCENT, true), lp(bottom = 10))
        hero.addView(label("$count", 43, C.TEXT, true), lp(bottom = 2))
        hero.addView(label("${if (count == 1) "посещённый сеанс" else "посещённых сеансов"}", 14, C.MUTED), lp(bottom = 14))
        hero.addView(progressLine("Культовый маршрут", (count.coerceAtMost(3) * 33), "${count.coerceAtMost(3)}/3"))
        page.addView(hero, lp(bottom = 20, top = 4))
        page.addView(sectionTitle("Коллекция достижений", null), lp(bottom = 10))
        achievementCard(page, "Первый кадр", "Забронируй первый билет", count >= 1, "01")
        achievementCard(page, "Киноман", "Посети 3 сеанса", count >= 3, "03")
        achievementCard(page, "Кино-исследователь", "Посети 5 сеансов", count >= 5, "✦")
        val challenge = card()
        challenge.addView(label("Задание недели", 12, C.ACCENT, true), lp(bottom = 7))
        challenge.addView(label("Посмотри фильмы разных жанров и эпох — так открываются новые отметки в кинопаспорте.", 14, C.TEXT), lp(bottom = 11))
        challenge.addView(actionButton("Выбрать фильм", C.SURFACE_3) { selectTab(AppRoute.ViewerHome) }, lp(height = dp(43)))
        page.addView(challenge, lp(top = 4, bottom = 14))
        setContentView(root)
    }

    private fun renderViewerProfile() {
        val (root, page) = scaffold("Профиль", "Аккаунт зрителя", AppRoute.ViewerProfile)
        val user = currentUser ?: return showLogin()
        val profile = card()
        profile.addView(circleInitials(user.name), lp(width = dp(60), height = dp(60), bottom = 13))
        profile.addView(label(user.name, 21, C.TEXT, true), lp(bottom = 4))
        profile.addView(label(user.email, 14, C.MUTED), lp(bottom = 12))
        profile.addView(pill("ЗРИТЕЛЬ", C.GREEN), lp(width = WRAP))
        page.addView(profile, lp(bottom = 14, top = 4))
        page.addView(menuCard("О приложении", "Версия, авторы и технологии", "ⓘ") { navigate(AppRoute.About) }, lp(bottom = 10))
        page.addView(menuCard("Мои билеты", "Посмотреть все бронирования", "▣") { selectTab(AppRoute.ViewerTickets) }, lp(bottom = 16))
        page.addView(actionButton("Выйти из аккаунта", C.SURFACE_2) { signOut() }, lp(height = dp(48)))
        setContentView(root)
    }

    private fun renderMovieDetails(movieId: Long) {
        val movie = database.movie(movieId) ?: return goBackWithToast("Фильм больше недоступен")
        val (root, page) = detailScaffold(movie.title)
        page.addView(poster(movie, 210), lp(bottom = 16))
        page.addView(label("${movie.genre}  ·  ${movie.durationMinutes} мин  ·  ${movie.ageRating}", 13, C.ACCENT, true), lp(bottom = 9))
        page.addView(label(movie.title, 28, C.TEXT, true), lp(bottom = 8))
        page.addView(label(movie.description, 15, C.MUTED), lp(bottom = 20))
        page.addView(sectionTitle("Выбери сеанс", null), lp(bottom = 10))
        val options = database.sessions(movie.id)
        if (options.isEmpty()) page.addView(label("Сеансов пока нет", 14, C.MUTED), lp(bottom = 14))
        options.forEach { session ->
            val sessionCard = card(C.SURFACE_2, radius = 16)
            val row = horizontal()
            val details = vertical()
            details.addView(label(KinoDatabase.formatSessionTime(session.startsAt), 16, C.TEXT, true))
            details.addView(label("${session.cinema} · ${session.hall}", 12, C.MUTED), lp(top = 4))
            row.addView(details, LinearLayout.LayoutParams(0, WRAP, 1f))
            row.addView(label("${formatMoney(session.price)} ₸", 15, C.ACCENT, true))
            sessionCard.addView(row, lp(bottom = 12))
            sessionCard.addView(actionButton("Выбрать места", C.ACCENT) {
                selectedSeats.clear()
                navigate(AppRoute.SessionSeats(session.id))
            }, lp(height = dp(43)))
            page.addView(sessionCard, lp(bottom = 10))
        }
        setContentView(root)
    }

    private fun renderSessionSeats(sessionId: Long) {
        val session = database.session(sessionId) ?: return goBackWithToast("Сеанс не найден")
        val firebaseViewer = firebaseGateway.isConfigured && currentUser?.firebaseUid != null
        if (firebaseViewer && session.firebaseId == null && !cloudSessionSyncInFlight && !cloudBookingSyncInProgress) {
            cloudSessionSyncInFlight = true
            firebaseGateway.syncSessions(currentUser?.role == AccountRole.STAFF) { result -> runOnUiThread {
                cloudSessionSyncInFlight = false
                val refreshed = database.session(sessionId)
                if (result.isSuccess && refreshed?.firebaseId != null && route == AppRoute.SessionSeats(sessionId)) {
                    renderSessionSeats(sessionId)
                } else if (result.isFailure) {
                    toast("Не удалось синхронизировать сеанс: ${firebaseError(result.exceptionOrNull()!!)}")
                } else if (refreshed?.firebaseId == null && route == AppRoute.SessionSeats(sessionId)) {
                    toast("Сеансы ещё не опубликованы. Попросите сотрудника войти в Firebase")
                }
            } }
        }
        val movie = database.movie(session.movieId)
        val (root, page) = detailScaffold("Выбор мест")
        page.addView(label(movie?.title ?: session.movieTitle, 22, C.TEXT, true), lp(bottom = 5))
        page.addView(label("${KinoDatabase.formatSessionTime(session.startsAt)} · ${session.cinema} · ${session.hall}", 13, C.MUTED), lp(bottom = 16))
        if (firebaseViewer && session.firebaseId == null) {
            page.addView(label("Ожидаем облачную синхронизацию сеанса…", 12, C.MUTED, gravity = Gravity.CENTER), lp(bottom = 12))
        }
        page.addView(label("Тип билета", 15, C.TEXT, true), lp(bottom = 8))
        val ticketTypes = horizontal()
        TicketType.entries.forEach { type ->
            ticketTypes.addView(ticketTypeOption(type, session.price, type == selectedTicketType) {
                selectedTicketType = type
                renderSessionSeats(session.id)
            }, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                if (type != TicketType.ADULT) marginStart = dp(6)
            })
        }
        page.addView(ticketTypes, lp(bottom = 15))
        val screen = label("ЭКРАН", 11, C.MUTED, true, Gravity.CENTER)
        screen.background = rounded(C.SURFACE_3, 10)
        page.addView(screen, lp(height = dp(32), left = 20, right = 20, bottom = 20))
        val legend = horizontal().apply { gravity = Gravity.CENTER }
        legend.addView(legendItem("Свободно", C.SURFACE_3))
        legend.addView(legendItem("Выбрано", C.ACCENT), lp(left = 14))
        legend.addView(legendItem("Занято", C.DISABLED), lp(left = 14))
        page.addView(legend, lp(bottom = 15))
        val seatWrap = vertical().apply { gravity = Gravity.CENTER }
        val booked = bookingRepository.bookedSeats(session.id) + remoteReservedSeats[session.id].orEmpty()
        if (firebaseGateway.isConfigured && session.firebaseId != null && cloudSeatSyncInFlight.add(session.id)) {
            firebaseGateway.fetchReservedSeats(session) { result -> runOnUiThread {
                cloudSeatSyncInFlight.remove(session.id)
                result.onSuccess {
                    remoteReservedSeats[session.id] = it
                    selectedSeats.removeAll(it)
                }
                if (route == AppRoute.SessionSeats(session.id)) renderSessionSeats(session.id)
            } }
        }
        val rows = (session.seatCount + SEATS_PER_ROW - 1) / SEATS_PER_ROW
        repeat(rows) { rowIndex ->
            val row = horizontal().apply { gravity = Gravity.CENTER }
            val rowName = ('A'.code + rowIndex).toChar().toString()
            row.addView(label(rowName, 11, C.MUTED, true, Gravity.CENTER), LinearLayout.LayoutParams(dp(20), dp(38)).apply { setMargins(dp(2), dp(4), dp(3), dp(4)) })
            repeat(SEATS_PER_ROW) { seatIndex ->
                val seatNumber = rowIndex * SEATS_PER_ROW + seatIndex + 1
                if (seatNumber <= session.seatCount) {
                    val seatName = "$rowName${seatIndex + 1}"
                    val isBooked = seatName in booked
                    val isSelected = seatName in selectedSeats
                    val seat = label(seatIndex.plus(1).toString(), 11, if (isBooked) C.MUTED else Color.WHITE, true, Gravity.CENTER)
                    seat.contentDescription = "Ряд $rowName, место ${seatIndex + 1}, ${if (isBooked) "занято" else if (isSelected) "выбрано" else "свободно"}"
                    seat.isEnabled = !isBooked
                    seat.background = rounded(when { isBooked -> C.DISABLED; isSelected -> C.ACCENT; else -> C.SURFACE_3 }, 8)
                    seat.alpha = if (isBooked) 0.58f else 1f
                    seat.setOnClickListener {
                        if (isBooked) toast("Это место уже занято")
                        else {
                            seat.animate().scaleX(0.86f).scaleY(0.86f).setDuration(75).withEndAction {
                                if (isSelected) selectedSeats.remove(seatName) else selectedSeats.add(seatName)
                                renderSessionSeats(session.id)
                            }.start()
                        }
                    }
                    row.addView(seat, LinearLayout.LayoutParams(dp(36), dp(38)).apply { setMargins(dp(3), dp(4), dp(3), dp(4)) })
                }
            }
            seatWrap.addView(row)
        }
        page.addView(seatWrap, lp(bottom = 18))
        val unitPrice = selectedTicketType.priceFor(session.price)
        val total = unitPrice * selectedSeats.size
        val sessionReady = !firebaseViewer || session.firebaseId != null
        val reserve = actionButton(
            when {
                !sessionReady -> "Синхронизация сеанса…"
                selectedSeats.isEmpty() -> "Выберите места"
                else -> "Перейти к оплате · ${formatMoney(total)} ₸"
            },
            if (selectedSeats.isEmpty() || !sessionReady) C.SURFACE_3 else C.ACCENT
        ) {
            if (!sessionReady) {
                toast("Подождите, пока сеанс синхронизируется с Firebase")
            } else if (selectedSeats.isEmpty()) {
                toast("Сначала выберите места")
            } else {
                selectedPaymentMethod = KinoDatabase.METHOD_KASPI_DEMO
                navigate(AppRoute.Payment(session.id, selectedSeats.toList().sorted(), selectedTicketType))
            }
        }
        reserve.isEnabled = sessionReady
        reserve.alpha = if (sessionReady) 1f else 0.7f
        page.addView(reserve, lp(height = dp(52), bottom = 8))
        page.addView(label("Цена за билет: ${formatMoney(unitPrice)} ₸ · После выбора мест откроется экран оплаты.", 12, C.MUTED, gravity = Gravity.CENTER), lp(bottom = 8))
        setContentView(root)
    }

    private fun renderPayment(sessionId: Long, seats: List<String>, ticketType: TicketType) {
        val session = database.session(sessionId) ?: return goBackWithToast("Сеанс больше недоступен")
        if (seats.isEmpty()) return goBackWithToast("Сначала выберите места")
        val (root, page) = detailScaffold("Оплата билета")
        val total = ticketType.priceFor(session.price) * seats.size
        page.addView(label("Подтверждение заказа", 24, C.TEXT, true), lp(bottom = 6, top = 5))
        page.addView(label("Проверь детали перед оплатой", 14, C.MUTED), lp(bottom = 16))
        val order = card(C.SURFACE_2, 18)
        order.addView(label(session.movieTitle, 18, C.TEXT, true), lp(bottom = 7))
        order.addView(label("${KinoDatabase.formatDate(session.startsAt)}\n${session.cinema} · ${session.hall}\nТип: ${ticketType.title}\nМеста: ${seats.joinToString()}", 13, C.MUTED), lp(bottom = 12))
        val totalRow = horizontal()
        totalRow.addView(label("К оплате", 14, C.TEXT, true), LinearLayout.LayoutParams(0, WRAP, 1f))
        totalRow.addView(label("${formatMoney(total)} ₸", 19, C.ACCENT, true))
        order.addView(totalRow)
        page.addView(order, lp(bottom = 20))

        page.addView(sectionTitle("Способ оплаты", null), lp(bottom = 10))
        paymentOption(page, KinoDatabase.METHOD_KASPI_DEMO, "QR Kaspi · учебная оплата", selectedPaymentMethod == KinoDatabase.METHOD_KASPI_DEMO) {
            selectedPaymentMethod = KinoDatabase.METHOD_KASPI_DEMO
            renderPayment(sessionId, seats, ticketType)
        }
        paymentOption(page, KinoDatabase.METHOD_CARD_DEMO, "Банковская карта · учебная оплата", selectedPaymentMethod == KinoDatabase.METHOD_CARD_DEMO) {
            selectedPaymentMethod = KinoDatabase.METHOD_CARD_DEMO
            renderPayment(sessionId, seats, ticketType)
        }
        page.addView(actionButton("Оплатить ${formatMoney(total)} ₸", C.ACCENT) {
            val user = currentUser
            if (user == null) {
                showLogin()
            } else {
                if (firebaseGateway.isConfigured && user.firebaseUid != null) {
                    firebaseGateway.createBooking(user, session, seats, ticketType, selectedPaymentMethod) { cloudResult -> runOnUiThread {
                        cloudResult.fold(
                            onSuccess = { code ->
                                when (val local = bookingRepository.createBooking(user.id, session.id, seats, selectedPaymentMethod, ticketType, code)) {
                                    is BookingResult.Created -> finishBooking(local, ticketType)
                                    is BookingResult.Error -> {
                                        syncBookingsFromCloud(force = true)
                                        toast("Бронь сохранена в Firebase, обновите список билетов: ${local.message}")
                                    }
                                }
                            },
                            onFailure = { toast(firebaseError(it)) }
                        )
                    } }
                } else {
                    when (val result = bookingRepository.createBooking(user.id, session.id, seats, selectedPaymentMethod, ticketType)) {
                        is BookingResult.Created -> finishBooking(result, ticketType)
                        is BookingResult.Error -> toast(result.message)
                    }
                }
            }
        }, lp(height = dp(52), top = 8, bottom = 12))
        page.addView(label("Тип: ${ticketType.title} · учебная оплата. Реальные деньги не списываются.", 12, C.MUTED, gravity = Gravity.CENTER), lp(bottom = 10))
        setContentView(root)
    }

    private fun paymentOption(parent: LinearLayout, method: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
        val option = horizontal().apply {
            background = rounded(if (selected) C.SURFACE_2 else C.SURFACE, 16, if (selected) C.ACCENT else C.BORDER)
            setPadding(dp(14), dp(13), dp(14), dp(13))
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        option.addView(label(if (selected) "●" else "○", 20, if (selected) C.ACCENT else C.MUTED, true, Gravity.CENTER), LinearLayout.LayoutParams(dp(30), dp(34)))
        val copy = vertical().apply { setPadding(dp(10), 0, dp(3), 0) }
        copy.addView(label(method, 14, C.TEXT, true))
        copy.addView(label(subtitle, 11, C.MUTED), lp(top = 3))
        option.addView(copy, LinearLayout.LayoutParams(0, WRAP, 1f))
        parent.addView(option, lp(bottom = 9))
    }

    private fun renderBookingConfirmed(confirmed: AppRoute.BookingConfirmed) {
        val (root, page) = detailScaffold("Бронь создана")
        page.addView(label("✓", 54, C.GREEN, true, Gravity.CENTER), lp(top = 28, bottom = 10))
        page.addView(label("Билет готов", 28, C.TEXT, true, Gravity.CENTER), lp(bottom = 8))
        page.addView(label("Покажи QR-код сотруднику при входе.", 14, C.MUTED, gravity = Gravity.CENTER), lp(bottom = 14))
        page.addView(qrImage(confirmed.code, 180), lp(width = dp(180), height = dp(180), bottom = 14).apply { gravity = Gravity.CENTER_HORIZONTAL })
        val ticket = card(C.SURFACE_2, 22)
        ticket.addView(label("КОД БРОНИ", 11, C.ACCENT, true), lp(bottom = 8))
        ticket.addView(label(confirmed.code, 28, C.TEXT, true), lp(bottom = 8))
        ticket.addView(label("Места: ${confirmed.seats.joinToString()}", 15, C.TEXT), lp(bottom = 5))
        ticket.addView(label("Тип билета: ${confirmed.ticketType.title}", 13, C.MUTED), lp(bottom = 5))
        ticket.addView(label("Итого: ${formatMoney(confirmed.total)} ₸", 15, C.TEXT, true), lp(bottom = 5))
        ticket.addView(label("Оплата: ${confirmed.paymentMethod}", 12, C.MUTED), lp(bottom = 4))
        ticket.addView(label("${confirmed.code} · покажи QR или сообщи код", 12, C.MUTED), lp(top = 4))
        page.addView(ticket, lp(bottom = 14))
        page.addView(actionButton("Открыть мои билеты", C.ACCENT) { selectTab(AppRoute.ViewerTickets) }, lp(height = dp(50), bottom = 10))
        page.addView(actionButton("Вернуться к афише", C.SURFACE_2) { selectTab(AppRoute.ViewerHome) }, lp(height = dp(48)))
        root.alpha = 0f
        root.translationY = dp(18).toFloat()
        setContentView(root)
        root.animate().alpha(1f).translationY(0f).setDuration(340).start()
    }

    private fun finishBooking(result: BookingResult.Created, ticketType: TicketType) {
        selectedSeats.clear()
        remoteReservedSeats.clear()
        route = AppRoute.BookingConfirmed(result.code, result.seats, result.total, selectedPaymentMethod, ticketType)
        routeHistory.clear()
        render()
        sendUserNotification("Билет забронирован", "${ticketType.title} · ${result.seats.joinToString()} · код ${result.code}")
        if (firebaseGateway.isConfigured) syncBookingsFromCloud(force = true)
    }

    private fun ticketTypeOption(type: TicketType, basePrice: Int, selected: Boolean, onClick: () -> Unit): View =
        vertical().apply {
            gravity = Gravity.CENTER
            background = rounded(if (selected) C.SURFACE_2 else C.SURFACE, 14, if (selected) C.ACCENT else C.BORDER)
            setPadding(dp(5), dp(10), dp(5), dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                animate().scaleX(0.96f).scaleY(0.96f).setDuration(65).withEndAction {
                    animate().scaleX(1f).scaleY(1f).setDuration(65).start()
                    onClick()
                }.start()
            }
            addView(label(type.title, 11, if (selected) C.ACCENT else C.TEXT, true, Gravity.CENTER))
            addView(label("${formatMoney(type.priceFor(basePrice))} ₸", 12, C.MUTED, gravity = Gravity.CENTER), lp(top = 4))
        }

    private fun renderStaffHome() {
        val (root, page) = scaffold("Панель кинотеатра", "ТЕСТОВЫЙ РЕЖИМ · ${currentUser?.name ?: "Сотрудник"}", AppRoute.StaffHome)
        val hero = card(C.SURFACE_2, 22)
        hero.addView(label("ДОБРО ПОЖАЛОВАТЬ", 11, C.ACCENT, true), lp(bottom = 7))
        hero.addView(label("Управляй сеансами и проверяй брони", 21, C.TEXT, true), lp(bottom = 8))
        hero.addView(label(if (currentUser?.firebaseUid != null) "Сеансы и бронирования синхронизируются через Firebase и кэшируются локально." else "Демо-профиль хранит расписание и бронирования в SQLite на этом устройстве.", 13, C.MUTED), lp())
        page.addView(hero, lp(bottom = 17, top = 4))
        val stats = horizontal()
        stats.addView(statCard("${database.sessionCount()}", "сеансов"), LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = dp(8) })
        stats.addView(statCard("${bookingRepository.bookingCount()}", "броней"), LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(8) })
        page.addView(stats, lp(bottom = 18))
        page.addView(menuCard("Расписание", "Добавляй сеансы и смотри афишу", "◷") { selectTab(AppRoute.StaffSessions) }, lp(bottom = 10))
        page.addView(menuCard("Бронирования", "Проверяй код билета при входе", "▣") { selectTab(AppRoute.StaffBookings) }, lp(bottom = 10))
        page.addView(menuCard("О приложении", "Авторы и используемые технологии", "ⓘ") { navigate(AppRoute.About) }, lp(bottom = 10))
        setContentView(root)
    }

    private fun renderStaffSessions() {
        val (root, page) = scaffold("Расписание", "Управление сеансами", AppRoute.StaffSessions)
        page.addView(actionButton("＋  Добавить сеанс", C.ACCENT) { showAddSessionDialog() }, lp(height = dp(48), bottom = 17, top = 2))
        page.addView(sectionTitle("Активные сеансы", "${database.sessions().size}"), lp(bottom = 10))
        database.sessions().forEach { session ->
            val item = card(C.SURFACE_2, 17)
            item.addView(label(session.movieTitle, 17, C.TEXT, true), lp(bottom = 6))
            item.addView(label("${KinoDatabase.formatSessionTime(session.startsAt)}\n${session.cinema} · ${session.hall}", 13, C.MUTED), lp(bottom = 8))
            item.addView(label("${formatMoney(session.price)} ₸ за место", 13, C.ACCENT, true))
            page.addView(item, lp(bottom = 10))
        }
        setContentView(root)
    }

    private fun renderStaffBookings() {
        syncBookingsFromCloud()
        val (root, page) = scaffold("Бронирования", "Проверка билетов", AppRoute.StaffBookings)
        val search = input("Найти по коду билета", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS)
        search.setText(bookingSearch)
        val searchRow = horizontal()
        searchRow.addView(search, LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginEnd = dp(8) })
        searchRow.addView(actionButton("Найти", C.SURFACE_3) {
            bookingSearch = search.text.toString().trim()
            renderStaffBookings()
        }, LinearLayout.LayoutParams(dp(78), dp(50)))
        page.addView(searchRow, lp(bottom = 14, top = 2))
        val bookings = bookingRepository.allBookings().filter {
            bookingSearch.isBlank() || it.code.contains(bookingSearch.trim(), ignoreCase = true)
        }
        if (bookings.isEmpty()) {
            emptyState(page, "Брони не найдены", if (bookingSearch.isBlank()) "Когда зритель забронирует билет, он появится здесь." else "Проверь код или очисти поиск.", null, null)
        } else bookings.forEach { booking ->
            val item = card(C.SURFACE_2, 17)
            item.addView(label(booking.movieTitle, 17, C.TEXT, true), lp(bottom = 5))
            item.addView(label("${booking.viewerName} · ${booking.code}", 12, C.ACCENT, true), lp(bottom = 7))
            item.addView(label("${KinoDatabase.formatDate(booking.startsAt)}\n${booking.cinema} · ${booking.hall}\nМеста: ${booking.seatNames.joinToString()}", 13, C.MUTED), lp(bottom = 10))
            if (booking.checkedIn) {
                item.addView(pill("БИЛЕТ ПРОВЕРЕН", C.GREEN), lp())
            } else if (booking.paymentStatus != TicketPaymentStatus.DEMO_PAID) {
                item.addView(label("${booking.paymentStatus} · вход недоступен", 12, C.MUTED, true), lp())
            } else {
                item.addView(actionButton("Отметить вход", C.ACCENT) {
                    val user = currentUser
                    if (firebaseGateway.isConfigured && user?.firebaseUid != null) {
                        firebaseGateway.markCheckedIn(booking.code) { result -> runOnUiThread {
                            result.fold(
                                onSuccess = {
                                    bookingRepository.markCheckedIn(booking.code)
                                    toast("Вход отмечен: ${booking.code}")
                                    syncBookingsFromCloud(force = true)
                                },
                                onFailure = { toast(firebaseError(it)) }
                            )
                        } }
                    } else {
                        if (bookingRepository.markCheckedIn(booking.code)) toast("Вход отмечен: ${booking.code}")
                        else toast("Билет не оплачен или уже проверен")
                        renderStaffBookings()
                    }
                }, lp(height = dp(42)))
            }
            page.addView(item, lp(bottom = 10))
        }
        setContentView(root)
    }

    private fun renderStaffProfile() {
        val (root, page) = scaffold("Профиль сотрудника", "Демо-аккаунт кинотеатра", AppRoute.StaffProfile)
        val user = currentUser ?: return showLogin()
        val profile = card()
        profile.addView(circleInitials(user.name), lp(width = dp(60), height = dp(60), bottom = 13))
        profile.addView(label(user.name, 21, C.TEXT, true), lp(bottom = 5))
        profile.addView(label(user.email, 14, C.MUTED), lp(bottom = 12))
        profile.addView(pill("СОТРУДНИК · ТЕСТОВЫЙ", C.ACCENT), lp(width = WRAP))
        page.addView(profile, lp(top = 4, bottom = 14))
        page.addView(menuCard("О приложении", "Авторы, версия и технологии", "ⓘ") { navigate(AppRoute.About) }, lp(bottom = 14))
        page.addView(actionButton("Выйти из аккаунта", C.SURFACE_2) { signOut() }, lp(height = dp(48)))
        setContentView(root)
    }

    private fun renderAbout() {
        val (root, page) = detailScaffold("О приложении")
        page.addView(brandMark(), lp(width = MATCH, height = dp(72), bottom = 10, top = 8))
        page.addView(label("КиноПульс", 27, C.TEXT, true, Gravity.CENTER), lp(bottom = 6))
        page.addView(label("Версия 1.4.2 · Android", 13, C.MUTED, gravity = Gravity.CENTER), lp(bottom = 19))
        val info = card()
        info.addView(label("О ПРОЕКТЕ", 11, C.ACCENT, true), lp(bottom = 8))
        info.addView(label("Приложение для зрителей и сотрудников кинотеатра: афиша, расписание, выбор мест, бронирование и демонстрационный возврат билетов, кинопаспорт и проверка входа.", 14, C.TEXT), lp())
        page.addView(info, lp(bottom = 11))
        val tech = card()
        tech.addView(label("ТЕХНОЛОГИИ", 11, C.ACCENT, true), lp(bottom = 8))
        listOf(
            "Kotlin · объектно-ориентированная архитектура",
            "Android SDK · нативные Android Views и анимации",
            "Firebase Authentication · облачные аккаунты и роли",
            "Cloud Firestore · общие сеансы, брони и атомарная блокировка мест",
            "Firebase Cloud Messaging · push-уведомления и тема kinopulse_updates",
            "SQLite · локальный кэш и автономный демо-режим",
            "ZXing Core · генерация QR-кодов",
            "Gradle · сборка проекта"
        ).forEach {
            tech.addView(label("•  $it", 14, C.TEXT), lp(bottom = 6))
        }
        page.addView(tech, lp(bottom = 11))
        page.addView(label(if (firebaseGateway.isConfigured) "Firebase SDK настроен в проекте${if (currentUser?.firebaseUid != null) " · вход выполнен через Firebase" else " · используется локальный демо-профиль"}" else "Firebase SDK подключён в коде; добавьте app/google-services.json и настройте Authentication, Firestore и FCM в Firebase Console.", 12, if (firebaseGateway.isConfigured) C.GREEN else C.MUTED), lp(bottom = 12))
        page.addView(actionButton("Экспортировать SQLite-базу", C.SURFACE_3) { exportDatabase() }, lp(height = dp(48), bottom = 8))
        page.addView(label("Можно также скопировать файл kinopulse.db через Android Studio → Device Explorer → data/data/kz.sakishov.kinopulse/databases/.", 12, C.MUTED), lp(bottom = 12))
        val authors = card()
        authors.addView(label("АВТОРЫ", 11, C.ACCENT, true), lp(bottom = 8))
        authors.addView(label("Сакишов Алдияр Жанибекович", 15, C.TEXT, true), lp(bottom = 3))
        authors.addView(label("Джомартов Дастан", 15, C.TEXT, true), lp(bottom = 3))
        authors.addView(label("Учебный проект · Satbayev University", 13, C.MUTED), lp())
        page.addView(authors, lp(bottom = 14))
        page.addView(label("Постеры предоставлены TMDB. This product uses the TMDB API but is not endorsed or certified by TMDB.", 11, C.MUTED), lp(bottom = 10))
        page.addView(label("Оплата и возврат в этой учебной версии имитируются: деньги не списываются и не переводятся. Возврат доступен до начала сеанса, пока билет не отмечен как использованный.", 12, C.MUTED), lp(bottom = 15))
        setContentView(root)
    }

    private fun showAddSessionDialog() {
        val movies = database.movies()
        if (movies.isEmpty()) return toast("Сначала добавьте фильм")
        val form = vertical().apply { setPadding(dp(20), dp(8), dp(20), dp(2)) }
        val movieSpinner = Spinner(this)
        movieSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, movies.map { it.title })
        val cinemaField = input("Кинотеатр", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS).apply { setText("КиноПульс · Алматы") }
        val hallField = input("Зал", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS).apply { setText("Зал 1") }
        val dateField = input("Дата и время: дд.ММ.гггг ЧЧ:мм", InputType.TYPE_CLASS_TEXT).apply { setText(defaultFutureTime()) }
        val priceField = input("Цена за место, ₸", InputType.TYPE_CLASS_NUMBER).apply {
            setText("2000")
            filters = arrayOf(android.text.InputFilter.LengthFilter(6))
        }
        form.addView(label("Фильм", 13, C.MUTED), lp(bottom = 4))
        form.addView(movieSpinner, lp(height = dp(48), bottom = 9))
        form.addView(cinemaField, lp(bottom = 8))
        form.addView(hallField, lp(bottom = 8))
        form.addView(dateField, lp(bottom = 8))
        form.addView(priceField, lp())
        val dialog = AlertDialog.Builder(this)
            .setTitle("Новый сеанс")
            .setView(form)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Сохранить", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val parsedTime = parseSessionTime(dateField.text.toString())
                val price = priceField.text.toString().toIntOrNull()
                if (cinemaField.text.toString().isBlank() || hallField.text.toString().isBlank()) {
                    dateField.error = null
                    hallField.error = "Укажите зал"
                } else if (parsedTime == null || parsedTime <= System.currentTimeMillis()) {
                    dateField.error = "Введите будущую дату и время"
                } else if (price == null || price < 0 || price > 100000) {
                    priceField.error = "Цена должна быть от 0 до 100 000 ₸"
                } else {
                    val createdId = database.addSession(
                        movies[movieSpinner.selectedItemPosition].id,
                        cinemaField.text.toString(),
                        hallField.text.toString(),
                        parsedTime,
                        price
                    )
                    if (createdId == null) {
                        toast("Не удалось сохранить сеанс")
                    } else {
                        val addedSession = database.session(createdId)
                        dialog.dismiss()
                        if (firebaseGateway.isConfigured && currentUser?.firebaseUid != null && addedSession != null) {
                            firebaseGateway.publishSession(addedSession) { result -> runOnUiThread {
                                result.fold(
                                    onSuccess = { toast("Сеанс добавлен и сохранён в Firebase") },
                                    onFailure = { toast("Сеанс сохранён на устройстве, Firebase: ${firebaseError(it)}") }
                                )
                            } }
                        } else toast("Сеанс добавлен")
                        renderStaffSessions()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun exportDatabase() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, "kinopulse_database.db")
        }
        try {
            database.readableDatabase
            startActivityForResult(intent, REQUEST_EXPORT_DATABASE)
        } catch (_: Exception) {
            toast("Не удалось открыть окно сохранения файла")
        }
    }

    private fun scaffold(title: String, subtitle: String, selected: AppRoute): Pair<LinearLayout, LinearLayout> {
        val root = vertical().apply { setBackgroundColor(C.BG) }
        val header = horizontal().apply {
            setPadding(dp(20), dp(13), dp(20), dp(13))
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(C.BG)
        }
        header.addView(brandMark(), LinearLayout.LayoutParams(dp(42), dp(42)))
        val titleBox = vertical().apply { setPadding(dp(8), 0, 0, 0) }
        titleBox.addView(label(title, 17, C.TEXT, true))
        titleBox.addView(label(subtitle, 11, C.MUTED), lp(top = 2))
        header.addView(titleBox, LinearLayout.LayoutParams(0, WRAP, 1f))
        val user = currentUser
        if (user != null) header.addView(pill(if (user.role == AccountRole.STAFF) "СОТРУДНИК" else "ЗРИТЕЛЬ", if (user.role == AccountRole.STAFF) C.ACCENT else C.GREEN), lp(width = WRAP))
        root.addView(header)
        val line = View(this).apply { setBackgroundColor(C.BORDER) }
        root.addView(line, LinearLayout.LayoutParams(MATCH, dp(1)))
        val scroll = ScrollView(this).apply { isFillViewport = true; clipToPadding = false }
        val page = vertical().apply { setPadding(dp(20), dp(17), dp(20), dp(16)) }
        scroll.addView(page, ViewGroup.LayoutParams(MATCH, WRAP))
        root.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        root.addView(bottomNavigation(selected))
        return root to page
    }

    private fun detailScaffold(title: String): Pair<LinearLayout, LinearLayout> {
        val root = vertical().apply { setBackgroundColor(C.BG) }
        val top = horizontal().apply {
            setPadding(dp(16), dp(10), dp(18), dp(10))
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(actionButton("‹  Назад", C.SURFACE_2) { goBack() }, LinearLayout.LayoutParams(0, dp(42), 0.28f))
        top.addView(label(title, 17, C.TEXT, true, Gravity.CENTER), LinearLayout.LayoutParams(0, WRAP, 0.72f))
        root.addView(top)
        val scroll = ScrollView(this).apply { isFillViewport = true; clipToPadding = false }
        val page = vertical().apply { setPadding(dp(20), dp(8), dp(20), dp(24)) }
        scroll.addView(page)
        root.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        return root to page
    }

    private fun plainPage(): LinearLayout = vertical().apply {
        setBackgroundColor(C.BG)
        setPadding(dp(24), dp(25), dp(24), dp(26))
    }

    private fun pageRoot(content: LinearLayout): View {
        val scroll = ScrollView(this).apply { isFillViewport = true; setBackgroundColor(C.BG); clipToPadding = false }
        scroll.addView(content, ViewGroup.LayoutParams(MATCH, WRAP))
        return scroll
    }

    private fun bottomNavigation(selected: AppRoute): LinearLayout {
        val bar = horizontal().apply {
            setPadding(dp(8), dp(7), dp(8), dp(8))
            gravity = Gravity.CENTER
            setBackgroundColor(C.SURFACE)
        }
        val items = if (currentUser?.role == AccountRole.STAFF) listOf(
            Triple("⌂", "Обзор", AppRoute.StaffHome),
            Triple("◷", "Сеансы", AppRoute.StaffSessions),
            Triple("▣", "Брони", AppRoute.StaffBookings),
            Triple("●", "Профиль", AppRoute.StaffProfile)
        ) else listOf(
            Triple("⌂", "Афиша", AppRoute.ViewerHome),
            Triple("▣", "Билеты", AppRoute.ViewerTickets),
            Triple("✦", "Кинопаспорт", AppRoute.ViewerPassport),
            Triple("●", "Профиль", AppRoute.ViewerProfile)
        )
        items.forEach { (icon, labelText, destination) ->
            val active = selected == destination
            val item = vertical().apply {
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setOnClickListener { selectTab(destination) }
                setPadding(dp(2), dp(4), dp(2), dp(3))
            }
            item.addView(label(icon, 24, if (active) C.ACCENT else C.MUTED, true, Gravity.CENTER), LinearLayout.LayoutParams(MATCH, dp(32)))
            item.addView(label(labelText, 10, if (active) C.TEXT else C.MUTED, active, Gravity.CENTER), lp(top = 1))
            bar.addView(item, LinearLayout.LayoutParams(0, WRAP, 1f))
        }
        return bar
    }

    private fun movieCard(movie: KinoMovie, onClick: () -> Unit): View {
        val shell = card(C.SURFACE, 18).apply { isClickable = true; isFocusable = true; setOnClickListener { onClick() } }
        val row = horizontal()
        row.addView(poster(movie, 150), LinearLayout.LayoutParams(dp(106), dp(150)))
        val details = vertical().apply { setPadding(dp(13), dp(4), dp(3), dp(2)) }
        details.addView(label(movie.ageRating, 11, C.ACCENT, true), lp(bottom = 7))
        details.addView(label(movie.title, 18, C.TEXT, true), lp(bottom = 5))
        details.addView(label(movie.genre, 12, C.MUTED), lp(bottom = 6))
        details.addView(label("${movie.durationMinutes} мин", 12, C.MUTED), lp(bottom = 8))
        details.addView(label("Сеансы и места  →", 12, C.ACCENT, true))
        row.addView(details, LinearLayout.LayoutParams(0, dp(150), 1f))
        shell.addView(row)
        return shell
    }

    private fun poster(movie: KinoMovie, heightDp: Int): FrameLayout {
        val placeholder = label(movie.title, 16, Color.WHITE, true, Gravity.CENTER).apply {
            setPadding(dp(10), dp(12), dp(10), dp(12))
            maxLines = 4
        }
        val frame = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(movie.posterColor, darken(movie.posterColor))
            ).apply { cornerRadius = dp(14).toFloat() }
            clipToOutline = true
        }
        val image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "Постер фильма ${movie.title}"
        }
        frame.addView(image, FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(placeholder, FrameLayout.LayoutParams(MATCH, MATCH))
        posterLoader().load(movie.posterPath, image, placeholder)
        frame.minimumHeight = dp(heightDp)
        return frame
    }

    private fun posterLoader(): MoviePosterLoader = posterLoader ?: MoviePosterLoader(applicationContext).also {
        posterLoader = it
    }

    private fun ticketCard(booking: KinoBooking): LinearLayout {
        val item = card(C.SURFACE_2, 18)
        val refunded = booking.paymentStatus == TicketPaymentStatus.DEMO_REFUNDED
        val refundable = !refunded && booking.paymentStatus == TicketPaymentStatus.DEMO_PAID &&
            !booking.checkedIn && booking.startsAt > System.currentTimeMillis()
        val top = horizontal()
        top.addView(label(booking.movieTitle, 17, C.TEXT, true), LinearLayout.LayoutParams(0, WRAP, 1f))
        val badgeText = when {
            booking.checkedIn -> "ПОСЕЩЁН"
            refunded -> "ВОЗВРАТ"
            else -> "АКТИВЕН"
        }
        val badgeColor = if (booking.checkedIn) C.GREEN else if (refunded) C.MUTED else C.ACCENT
        top.addView(pill(badgeText, badgeColor))
        item.addView(top, lp(bottom = 9))
        item.addView(label("${booking.cinema} · ${booking.hall}\n${KinoDatabase.formatDate(booking.startsAt)}", 13, C.MUTED), lp(bottom = 9))
        item.addView(label("Места: ${booking.seatNames.joinToString()}", 13, C.TEXT), lp(bottom = 7))
        item.addView(label("Тип билета: ${booking.ticketType.title}", 12, C.MUTED), lp(bottom = 5))
        item.addView(label(booking.code, 16, C.ACCENT, true), lp(bottom = 5))
        item.addView(label("${booking.paymentStatus} · ${booking.paymentMethod}", 12, if (refunded) C.MUTED else C.GREEN), lp(bottom = 4))
        item.addView(label("Сумма: ${formatMoney(booking.totalPrice)} ₸", 12, C.MUTED), lp(bottom = 10))
        if (refunded) {
            booking.refundedAt?.let { refundedAt ->
                item.addView(label("Возврат оформлен ${KinoDatabase.formatDate(refundedAt)}", 12, C.MUTED), lp(bottom = 10))
            }
        } else {
            item.addView(actionButton("Показать QR-код", C.SURFACE_3) { showQrDialog(booking.code) }, lp(height = dp(42)))
            if (refundable) {
                item.addView(actionButton("Вернуть билет · ${formatMoney(booking.totalPrice)} ₸", C.SURFACE_3) {
                    confirmRefund(booking)
                }, lp(height = dp(44), top = 8))
            }
        }
        return item
    }

    private fun confirmRefund(booking: KinoBooking) {
        val user = currentUser ?: return showLogin()
        AlertDialog.Builder(this)
            .setTitle("Вернуть билет?")
            .setMessage(
                "Будет оформлен демонстрационный возврат ${formatMoney(booking.totalPrice)} ₸. " +
                    "Место снова станет доступно. Реальный платёж в учебной версии не выполняется."
            )
            .setNegativeButton("Оставить билет", null)
            .setPositiveButton("Оформить возврат") { _, _ ->
                if (firebaseGateway.isConfigured && user.firebaseUid != null) {
                    firebaseGateway.refundBooking(booking.code) { result -> runOnUiThread {
                        result.fold(
                            onSuccess = { amount ->
                                toast("Возврат ${formatMoney(amount)} ₸ оформлен · демо")
                                sendUserNotification("Возврат оформлен", "Бронь ${booking.code} · ${formatMoney(amount)} ₸")
                                syncBookingsFromCloud(force = true)
                            },
                            onFailure = { toast(firebaseError(it)) }
                        )
                    } }
                } else {
                    when (val result = refundService.refund(user.id, booking.code)) {
                        is RefundResult.Refunded -> {
                            toast("Возврат ${formatMoney(result.amount)} ₸ оформлен · демо")
                            sendUserNotification("Возврат оформлен", "Бронь ${booking.code} · ${formatMoney(result.amount)} ₸")
                            renderViewerTickets()
                        }
                        is RefundResult.Error -> toast(result.message)
                    }
                }
            }
            .show()
    }

    private fun qrImage(value: String, sizeDp: Int): View {
        val bitmap = createQrBitmap(value, dp(sizeDp))
        if (bitmap == null) {
            return label("QR-код недоступен", 13, C.MUTED, gravity = Gravity.CENTER).apply {
                background = rounded(Color.WHITE, 14)
                contentDescription = "Не удалось создать QR-код билета $value"
            }
        }
        return ImageView(this).apply {
            contentDescription = "QR-код билета $value"
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rounded(Color.WHITE, 14)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setImageBitmap(bitmap)
        }
    }

    private fun createQrBitmap(value: String, sizePx: Int): Bitmap? = try {
        val matrix = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            for (x in 0 until sizePx) {
                pixels[y * sizePx + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888)
    } catch (_: WriterException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun showQrDialog(code: String) {
        val content = vertical().apply {
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(8), dp(20), dp(10))
        }
        content.addView(qrImage(code, 220), LinearLayout.LayoutParams(dp(220), dp(220)))
        content.addView(label(code, 15, C.TEXT, true, Gravity.CENTER), lp(top = 12, bottom = 4))
        content.addView(label("Покажи этот QR-код сотруднику кинотеатра.", 12, C.MUTED, gravity = Gravity.CENTER))
        AlertDialog.Builder(this)
            .setTitle("QR-код билета")
            .setView(content)
            .setPositiveButton("Готово", null)
            .show()
    }

    private fun menuCard(title: String, subtitle: String, icon: String, onClick: () -> Unit): LinearLayout {
        val item = horizontal().apply {
            background = rounded(C.SURFACE, 17)
            setPadding(dp(14), dp(13), dp(14), dp(13))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            gravity = Gravity.CENTER_VERTICAL
        }
        val symbol = label(icon, 20, C.ACCENT, true, Gravity.CENTER).apply { background = rounded(C.SURFACE_3, 12) }
        item.addView(symbol, LinearLayout.LayoutParams(dp(42), dp(42)))
        val desc = vertical().apply { setPadding(dp(12), 0, dp(7), 0) }
        desc.addView(label(title, 15, C.TEXT, true))
        desc.addView(label(subtitle, 11, C.MUTED), lp(top = 3))
        item.addView(desc, LinearLayout.LayoutParams(0, WRAP, 1f))
        item.addView(label("›", 24, C.MUTED, true, Gravity.CENTER))
        return item
    }

    private fun statCard(value: String, caption: String): LinearLayout = card(C.SURFACE_2, 17).apply {
        addView(label(value, 26, C.TEXT, true), lp(bottom = 3))
        addView(label(caption, 12, C.MUTED))
    }

    private fun achievementCard(parent: LinearLayout, title: String, subtitle: String, unlocked: Boolean, mark: String) {
        val item = horizontal().apply { background = rounded(C.SURFACE, 16); setPadding(dp(12), dp(11), dp(12), dp(11)); gravity = Gravity.CENTER_VERTICAL }
        val badge = label(mark, 14, if (unlocked) Color.WHITE else C.MUTED, true, Gravity.CENTER).apply {
            background = rounded(if (unlocked) C.ACCENT else C.SURFACE_3, 13)
        }
        item.addView(badge, LinearLayout.LayoutParams(dp(42), dp(42)))
        val copy = vertical().apply { setPadding(dp(11), 0, 0, 0) }
        copy.addView(label(title, 14, C.TEXT, true))
        copy.addView(label(subtitle, 11, C.MUTED), lp(top = 3))
        item.addView(copy, LinearLayout.LayoutParams(0, WRAP, 1f))
        item.addView(label(if (unlocked) "✓" else "🔒", 16, if (unlocked) C.GREEN else C.MUTED, true))
        parent.addView(item, lp(bottom = 8))
    }

    private fun progressLine(title: String, percent: Int, trailing: String): LinearLayout {
        val outer = vertical()
        val header = horizontal()
        header.addView(label(title, 13, C.TEXT, true), LinearLayout.LayoutParams(0, WRAP, 1f))
        header.addView(label(trailing, 12, C.MUTED, true))
        outer.addView(header, lp(bottom = 7))
        val track = FrameLayout(this).apply { background = rounded(C.BG, 20) }
        val fill = View(this).apply { background = rounded(C.ACCENT, 20) }
        track.addView(fill, FrameLayout.LayoutParams((dp(250) * percent.coerceIn(0, 100) / 100).coerceAtLeast(if (percent > 0) dp(8) else 0), dp(7), Gravity.START))
        outer.addView(track, lp(height = dp(7)))
        return outer
    }

    private fun legendItem(textValue: String, color: Int): LinearLayout {
        val row = horizontal().apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(View(this).apply { background = rounded(color, 4) }, LinearLayout.LayoutParams(dp(12), dp(12)))
        row.addView(label(textValue, 10, C.MUTED), lp(left = 5))
        return row
    }

    private fun circleInitials(name: String): TextView = label(name.trim().split(Regex("\\s+")).take(2).mapNotNull { it.firstOrNull()?.toString() }.joinToString(""), 18, Color.WHITE, true, Gravity.CENTER).apply {
        background = rounded(C.ACCENT, 40)
    }

    private fun pill(textValue: String, color: Int): TextView = label(textValue, 9, color, true, Gravity.CENTER).apply {
        setPadding(dp(9), dp(6), dp(9), dp(6))
        background = rounded(withAlpha(color, 35), 18)
    }

    private fun sectionTitle(title: String, trailing: String?): LinearLayout {
        val row = horizontal().apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(label(title, 19, C.TEXT, true), LinearLayout.LayoutParams(0, WRAP, 1f))
        if (trailing != null) row.addView(label(trailing, 12, C.MUTED))
        return row
    }

    private fun emptyState(parent: LinearLayout, title: String, description: String, action: String?, onAction: (() -> Unit)?) {
        val state = card(C.SURFACE, 18).apply { gravity = Gravity.CENTER; setPadding(dp(20), dp(28), dp(20), dp(28)) }
        state.addView(label("◌", 37, C.ACCENT, true, Gravity.CENTER), lp(bottom = 10))
        state.addView(label(title, 17, C.TEXT, true, Gravity.CENTER), lp(bottom = 7))
        state.addView(label(description, 13, C.MUTED, false, Gravity.CENTER), lp(bottom = if (action != null) 13 else 0))
        if (action != null && onAction != null) state.addView(actionButton(action, C.SURFACE_3, onAction), lp(height = dp(43)))
        parent.addView(state)
    }

    private fun brandMark(): View = FrameLayout(this).apply {
        val monogram = TextView(this@MainActivity).apply {
            text = "K"
            textSize = 22f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = rounded(C.ACCENT, 21)
            contentDescription = "Логотип КиноПульс"
        }
        addView(monogram, FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER))
    }

    private fun topLine(left: String, title: String, onBack: () -> Unit): LinearLayout = horizontal().apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(actionButton("‹  $left", C.SURFACE_2, onBack), LinearLayout.LayoutParams(dp(100), dp(42)))
        addView(label(title, 18, C.TEXT, true, Gravity.CENTER), LinearLayout.LayoutParams(0, WRAP, 1f))
    }

    private fun input(hintText: String, type: Int): EditText = EditText(this).apply {
        hint = hintText
        setTextColor(C.TEXT)
        setHintTextColor(C.MUTED)
        textSize = 15f
        inputType = type
        setSingleLine(true)
        setPadding(dp(14), 0, dp(14), 0)
        background = rounded(C.SURFACE_2, 14, C.BORDER)
        minHeight = dp(50)
        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
    }

    private fun actionButton(textValue: String, backgroundColor: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        text = textValue
        textSize = 14f
        setTextColor(if (backgroundColor == C.ACCENT || backgroundColor == C.DARK_ACCENT) Color.WHITE else C.TEXT)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        background = rounded(backgroundColor, 14)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun label(textValue: String, size: Int, color: Int, bold: Boolean = false, gravity: Int = Gravity.START): TextView = TextView(this).apply {
        text = textValue
        textSize = size.toFloat()
        setTextColor(color)
        this.gravity = gravity
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setLineSpacing(dp(2).toFloat(), 1f)
        includeFontPadding = true
    }

    private fun card(color: Int = C.SURFACE, radius: Int = 18): LinearLayout = vertical().apply {
        background = rounded(color, radius)
        setPadding(dp(15), dp(15), dp(15), dp(15))
        elevation = dp(1).toFloat()
    }

    private fun vertical(): LinearLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun horizontal(): LinearLayout = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != null) setStroke(dp(1), strokeColor)
    }

    private fun selectTab(destination: AppRoute) {
        routeHistory.clear()
        selectedSeats.clear()
        route = destination
        render()
    }

    private fun enter(user: KinoUser) {
        currentUser = user
        preferences.edit().putLong(KEY_USER_ID, user.id).apply()
        routeHistory.clear()
        selectedSeats.clear()
        route = if (user.role == AccountRole.STAFF) AppRoute.StaffHome else AppRoute.ViewerHome
        render()
        ensureNotificationPermission()
        if (firebaseGateway.isConfigured && user.firebaseUid != null) {
            firebaseGateway.subscribeToCinemaUpdates()
            firebaseGateway.refreshMessagingToken()
            syncBookingsFromCloud(force = true)
        }
    }

    private fun signOut() {
        firebaseGateway.signOut()
        preferences.edit().remove(KEY_USER_ID).apply()
        currentUser = null
        routeHistory.clear()
        selectedSeats.clear()
        route = AppRoute.Login
        render()
    }

    private fun syncBookingsFromCloud(force: Boolean = false, rerender: Boolean = true) {
        val user = currentUser ?: return
        if (!firebaseGateway.isConfigured || user.firebaseUid == null || cloudBookingSyncInProgress) return
        val now = System.currentTimeMillis()
        if (!force && now - lastCloudBookingSyncAt < CLOUD_SYNC_INTERVAL_MS) return
        lastCloudBookingSyncAt = now
        cloudBookingSyncInProgress = true
        firebaseGateway.syncSessions(user.role == AccountRole.STAFF) { sessionsResult -> runOnUiThread {
            if (sessionsResult.isFailure && force) toast("Firebase: ${firebaseError(sessionsResult.exceptionOrNull()!!)}")
            firebaseGateway.syncBookings(user.role == AccountRole.STAFF) { bookingsResult -> runOnUiThread {
                cloudBookingSyncInProgress = false
                bookingsResult.onFailure { if (force) toast("Брони не синхронизированы: ${firebaseError(it)}") }
                val currentRoute = route
                val shouldRefresh = currentRoute == AppRoute.ViewerHome || currentRoute == AppRoute.ViewerTickets ||
                    currentRoute == AppRoute.StaffBookings || currentRoute == AppRoute.StaffHome ||
                    (currentRoute is AppRoute.SessionSeats && database.session(currentRoute.sessionId)?.firebaseId != null)
                if (rerender && bookingsResult.isSuccess && shouldRefresh) render()
            } }
        } }
    }

    private fun sendUserNotification(title: String, message: String) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            pendingNotification = title to message
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_POST_NOTIFICATIONS)
            return
        }
        KinoNotifications.show(this, title, message)
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_POST_NOTIFICATIONS)
        }
    }

    @Deprecated("Deprecated by Android in favor of Activity Result APIs; retained for minSdk 24 compatibility")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_POST_NOTIFICATIONS && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            pendingNotification?.let { (title, message) -> KinoNotifications.show(this, title, message) }
        }
        if (requestCode == REQUEST_POST_NOTIFICATIONS) pendingNotification = null
    }

    private fun firebaseError(error: Throwable): String {
        val text = error.message.orEmpty().lowercase(Locale.ROOT)
        return when {
            text.contains("network") || text.contains("unavailable") -> "Нет подключения к интернету"
            text.contains("password") || text.contains("credential") || text.contains("auth") -> "Не удалось войти. Проверьте email и пароль"
            text.contains("already in use") || text.contains("already exists") -> "Аккаунт с таким email уже существует"
            text.contains("permission") -> "Нет доступа к Firebase. Проверьте роль и Firestore Rules"
            else -> error.localizedMessage ?: "Неизвестная ошибка Firebase"
        }
    }

    private fun showLogin() {
        signOut()
    }

    private fun goBack() {
        if (popRoute()) render()
        else selectTab(if (currentUser?.role == AccountRole.STAFF) AppRoute.StaffHome else AppRoute.ViewerHome)
    }

    private fun popRoute(): Boolean {
        if (routeHistory.isEmpty()) return false
        val current = route
        route = routeHistory.removeAt(routeHistory.lastIndex)
        selectedSeats.clear()
        if (current is AppRoute.Payment && route is AppRoute.SessionSeats) {
            selectedSeats.addAll(current.seats)
        }
        return true
    }

    private fun goBackWithToast(message: String) {
        toast(message)
        goBack()
    }

    private fun defaultFutureTime(): String {
        val date = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1); set(Calendar.HOUR_OF_DAY, 19); set(Calendar.MINUTE, 30) }.time
        return SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.ROOT).format(date)
    }

    private fun parseSessionTime(value: String): Long? {
        return try {
            val normalized = value.trim()
            val formatter = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.ROOT).apply { isLenient = false }
            val parsed = formatter.parse(normalized) ?: return null
            if (formatter.format(parsed) == normalized) parsed.time else null
        } catch (_: ParseException) {
            null
        }
    }

    private fun formatMoney(value: Int): String = String.format(Locale("ru"), "%,d", value).replace('\u00a0', ' ')
    private fun darken(color: Int): Int = Color.rgb((Color.red(color) * .68f).toInt(), (Color.green(color) * .68f).toInt(), (Color.blue(color) * .68f).toInt())
    private fun withAlpha(color: Int, alpha: Int): Int = Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun lp(
        width: Int = MATCH,
        height: Int = WRAP,
        left: Int = 0,
        top: Int = 0,
        right: Int = 0,
        bottom: Int = 0
    ) = LinearLayout.LayoutParams(width, height).apply {
        setMargins(dp(left), dp(top), dp(right), dp(bottom))
    }

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        private const val KEY_USER_ID = "logged_in_user_id"
        private const val REQUEST_EXPORT_DATABASE = 7104
        private const val REQUEST_POST_NOTIFICATIONS = 7105
        private const val CLOUD_SYNC_INTERVAL_MS = 15_000L
        private const val SEATS_PER_ROW = 6
    }
}

private object C {
    const val BG = 0xFF0C0E13.toInt()
    const val SURFACE = 0xFF151922.toInt()
    const val SURFACE_2 = 0xFF1D2430.toInt()
    const val SURFACE_3 = 0xFF2A3341.toInt()
    const val BORDER = 0xFF303A49.toInt()
    const val TEXT = 0xFFF5F6F8.toInt()
    const val MUTED = 0xFFA2ACBA.toInt()
    const val ACCENT = 0xFFFF725E.toInt()
    const val DARK_ACCENT = 0xFFD95544.toInt()
    const val GREEN = 0xFF6ED3A5.toInt()
    const val DISABLED = 0xFF414956.toInt()
}

