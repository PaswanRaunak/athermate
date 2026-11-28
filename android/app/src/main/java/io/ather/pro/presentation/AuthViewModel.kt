package io.ather.pro.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.ather.pro.data.auth.AuthExpiredException
import io.ather.pro.data.auth.AuthSession
import io.ather.pro.data.auth.AuthStep
import io.ather.pro.data.auth.AuthUiState
import io.ather.pro.data.auth.AtherAuthApi
import io.ather.pro.data.auth.DiscoveredScooter
import io.ather.pro.data.auth.PhoneNumbers
import io.ather.pro.data.auth.JwtExpiry
import io.ather.pro.data.auth.LoginPkce
import io.ather.pro.data.auth.SecureSessionStore
import io.ather.pro.data.repository.AtherRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class AuthViewModel(
    private val sessionStore: SecureSessionStore,
    private val authApi: AtherAuthApi,
    private val repository: AtherRepository
) : ViewModel() {

    private val _ui = MutableStateFlow(initialState())
    val ui: StateFlow<AuthUiState> = _ui.asStateFlow()

    init {
        viewModelScope.launch {
            sessionStore.session.collect { session ->
                if (session?.isComplete == true) {
                    repository.applyCredentials(session.token, session.vehicleUuid)
                    _ui.update {
                        it.copy(
                            step = AuthStep.READY,
                            session = session,
                            isLoading = false,
                            errorMessage = null
                        )
                    }
                    maybeProactiveRefresh(session)
                } else if (session != null && session.canRefresh) {
                    // Loaded from disk already expired but refreshable — renew via 6h71
                    // (no App Check) instead of dumping the user at the login screen.
                    ensureFreshSession()
                } else if (session == null && _ui.value.step == AuthStep.READY) {
                    repository.clearCredentials()
                    _ui.update {
                        AuthUiState(step = AuthStep.PHONE, phone = it.phone, countryCode = it.countryCode)
                    }
                }
            }
        }
        // A mid-session 401 (repository.flags authenticationRequired) is renewed
        // silently when a refresh token exists; only a dead refresh token drops
        // the user at the login screen.
        viewModelScope.launch {
            repository.authenticationRequired.collect { reason ->
                if (reason != null && sessionStore.current()?.canRefresh == true) {
                    ensureFreshSession()
                }
            }
        }
    }

    fun onPhoneChanged(value: String) {
        if (_ui.value.isLoading) return
        val input = value.filter { it in '0'..'9' || it == '+' || it == ' ' || it == '-' || it == '(' || it == ')' }.take(32)
        _ui.update { state ->
            val international = if (input.trim().startsWith("+")) PhoneNumbers.normalize(input, state.countryCode) else null
            state.copy(phone = international?.national ?: input,
                countryCode = international?.region ?: state.countryCode, errorMessage = null)
        }
    }

    fun onCountryChanged(region: String) {
        if (_ui.value.isLoading || _ui.value.step != AuthStep.PHONE) return
        if (PhoneNumbers.countries.none { it.region == region }) return
        _ui.update { it.copy(countryCode = region, errorMessage = null) }
    }

    fun onOtpChanged(value: String) {
        if (_ui.value.isLoading) return
        _ui.update { it.copy(otp = value.filter { ch -> ch in '0'..'9' }.take(8), errorMessage = null) }
    }

    fun requestOtp() {
        val current = _ui.value
        if (current.isLoading || current.step !in listOf(AuthStep.PHONE, AuthStep.OTP)) return
        if (current.step == AuthStep.OTP && System.currentTimeMillis() < current.resendAvailableAtMillis) return
        val number = PhoneNumbers.normalize(current.phone, current.countryCode)
        if (number == null) {
            _ui.update { it.copy(errorMessage = "Enter a valid mobile number for the selected country") }
            return
        }
        // V2 login protocol (official 13.6.0): PKCE challenge goes with the OTP
        // request, the verifier proves possession at verify time.
        val pkce = LoginPkce.newPair()
        _ui.update { it.copy(phone = number.national, countryCode = number.region, pkce = pkce,
            isLoading = true, errorMessage = null) }
        authApi.requestOtpV2(number.national, number.region, pkce, whatsapp = false) { result ->
            _ui.update { state ->
                result.fold(
                    onSuccess = {
                        state.copy(step = AuthStep.OTP, otp = "", isLoading = false, errorMessage = null,
                            resendAvailableAtMillis = System.currentTimeMillis() + 30_000L)
                    },
                    onFailure = { error ->
                        state.copy(
                            isLoading = false,
                            pkce = null,
                            errorMessage = explainAuthError(error.message ?: "Could not send OTP")
                        )
                    }
                )
            }
        }
    }

    fun verifyOtp() {
        val state = _ui.value
        if (state.isLoading || state.step != AuthStep.OTP) return
        val phone = state.phone.trim()
        val otp = state.otp.trim()
        val pkce = state.pkce ?: run {
            _ui.update { it.copy(errorMessage = "Restart the sign-in — the OTP request did not complete.") }
            return
        }
        if (otp.length < 4) {
            _ui.update { it.copy(errorMessage = "Enter the OTP from SMS") }
            return
        }
        _ui.update { it.copy(isLoading = true, errorMessage = null) }
        authApi.verifyOtpV2(phone, otp, state.countryCode, pkce, whatsapp = false) { result ->
            result.fold(
                onSuccess = { login ->
                    discoverScooters(login.token, phone, login.refreshToken)
                },
                onFailure = { error ->
                    _ui.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = explainAuthError(error.message)
                        )
                    }
                }
            )
        }
    }

    /**
     * Advanced sign-in: paste a session token (JWT) and/or a refresh token
     * captured from your own logged-in device. A refresh token alone is enough —
     * it is exchanged for a fresh JWT via cerberus 6h71, which is not behind
     * Firebase App Check, and then keeps renewing the session automatically.
     */
    fun signInWithToken(paste: String) {
        if (_ui.value.isLoading) return
        val parts = paste.trim().split(Regex("[\\s,;]+")).filter { it.isNotBlank() }
        val jwt = parts.firstOrNull { it.count { ch -> ch == '.' } == 2 && it.length > 40 }
        val refresh = parts.firstOrNull { it != jwt }
        when {
            jwt != null -> {
                _ui.update { it.copy(isLoading = true, errorMessage = null) }
                discoverScooters(jwt, "", refresh)
            }
            refresh != null -> {
                _ui.update { it.copy(isLoading = true, errorMessage = null) }
                authApi.refreshSession(refresh) { result ->
                    result.fold(
                        onSuccess = { login ->
                            discoverScooters(login.token, "", login.refreshToken)
                        },
                        onFailure = { error ->
                            _ui.update {
                                it.copy(
                                    isLoading = false,
                                    errorMessage = explainAuthError(
                                        error.message ?: "Refresh token was rejected"
                                    )
                                )
                            }
                        }
                    )
                }
            }
            else -> {
                _ui.update {
                    it.copy(errorMessage = "Paste the session JWT (three dot-separated parts) or the refresh token from your login capture")
                }
            }
        }
    }

    private var refreshInFlight = false

    /**
     * Renew the access JWT from the stored refresh token (cerberus 6h71, no App
     * Check). Success re-saves the session — the collector above re-enters READY
     * with the new token and the rotated refresh token.
     */
    fun ensureFreshSession() {
        if (refreshInFlight) return
        val session = sessionStore.current() ?: return
        val refreshToken = session.refreshToken?.takeIf { it.isNotBlank() } ?: return
        refreshInFlight = true
        _ui.update { it.copy(isLoading = true, errorMessage = null) }
        authApi.refreshSession(refreshToken) { result ->
            refreshInFlight = false
            result.fold(
                onSuccess = { login ->
                    sessionStore.save(
                        session.copy(
                            token = login.token,
                            refreshToken = login.refreshToken,
                            expiresAtEpochSec = JwtExpiry.expiresAtEpochSec(login.token)
                        )
                    )
                },
                onFailure = { error ->
                    // Refresh token dead — the only honest way out is a fresh sign-in.
                    repository.clearCredentials()
                    sessionStore.clear()
                    _ui.update {
                        AuthUiState(
                            step = AuthStep.PHONE,
                            phone = session.phone.orEmpty(),
                            countryCode = session.countryCode,
                            errorMessage = "Session expired and could not be renewed (${error.message}). Sign in again with OTP, or paste a fresh refresh token."
                        )
                    }
                }
            )
        }
    }

    /** Silent renewal when the access JWT is close to expiry, before it interrupts a ride. */
    private fun maybeProactiveRefresh(session: AuthSession) {
        if (!session.canRefresh || refreshInFlight) return
        val exp = session.expiresAtEpochSec ?: return
        val remainingSec = exp - System.currentTimeMillis() / 1000L
        if (remainingSec < 48L * 3600L) ensureFreshSession()
    }

    /** Translate server gates into honest, actionable guidance. */
    private fun explainAuthError(message: String?): String {
        val raw = message ?: return "Sign-in failed. Please try again."
        if (raw.contains("[appcheck:missing]") || raw.contains("[appcheck:invalid]") ||
            raw.contains("Outdated App version", ignoreCase = true)) {
            return "Ather requires the official app (Google Play verification) for fresh OTP logins — " +
                "independent apps cannot pass that check. The reliable way in: paste a refresh " +
                "token from a login capture in Advanced options below — it signs you in and " +
                "renews itself automatically from then on (no OTP needed ever again). " +
                "A session JWT from a logged-in device also works. See docs/AUTH-MIGRATION.md."
        }
        return raw
    }

    fun selectScooter(scooter: DiscoveredScooter) {
        val token = _ui.value.pendingToken ?: return
        completeSession(token, scooter, _ui.value.phone, _ui.value.pendingRefreshToken)
    }

    fun retryScooters() {
        val token = _ui.value.pendingToken ?: return
        _ui.update { it.copy(isLoading = true, errorMessage = null) }
        discoverScooters(token, _ui.value.phone, _ui.value.pendingRefreshToken)
    }

    fun backToPhone() {
        _ui.update {
            it.copy(
                step = AuthStep.PHONE,
                otp = "",
                pendingToken = null,
                scooters = emptyList(),
                isLoading = false,
                errorMessage = null
            )
        }
    }

    fun logout() {
        repository.clearCredentials()
        sessionStore.clear()
        _ui.value = AuthUiState()
    }

    private fun discoverScooters(token: String, phone: String, refreshToken: String? = null) {
        authApi.fetchScooters(token) { result ->
            result.fold(
                onSuccess = { scooters ->
                    // Scooter details already surface in the app after sign-in, so no
                    // chooser: the first linked scooter completes the session directly.
                    if (scooters.isNotEmpty()) {
                        completeSession(token, scooters.first(), phone, refreshToken)
                    } else {
                        _ui.update {
                            it.copy(
                                step = AuthStep.SCOOTER_SELECT,
                                pendingToken = token,
                                pendingRefreshToken = refreshToken,
                                scooters = emptyList(),
                                isLoading = false,
                                errorMessage = "No scooters linked on this account yet."
                            )
                        }
                    }
                },
                onFailure = { error ->
                    if (error is AuthExpiredException) {
                        sessionStore.clear()
                        _ui.update {
                            AuthUiState(
                                step = AuthStep.PHONE,
                                phone = phone,
                                countryCode = _ui.value.countryCode,
                                errorMessage = error.message
                            )
                        }
                    } else {
                        _ui.update {
                            it.copy(
                                step = AuthStep.SCOOTER_SELECT,
                                pendingToken = token,
                                pendingRefreshToken = refreshToken,
                                scooters = emptyList(),
                                isLoading = false,
                                errorMessage = error.message
                                    ?: "Could not load scooters. Tap Retry."
                            )
                        }
                    }
                }
            )
        }
    }

    private fun completeSession(
        token: String,
        scooter: DiscoveredScooter,
        phone: String,
        refreshToken: String?
    ) {
        val session = AuthSession(
            token = token,
            vehicleUuid = scooter.uuid,
            phone = phone,
            countryCode = _ui.value.countryCode,
            displayName = scooter.displayName,
            expiresAtEpochSec = JwtExpiry.expiresAtEpochSec(token),
            refreshToken = refreshToken
        )
        sessionStore.save(session)
        repository.applyCredentials(session.token, session.vehicleUuid)
        _ui.update {
            it.copy(
                step = AuthStep.READY,
                session = session,
                isLoading = false,
                errorMessage = null,
                pendingToken = null,
                pendingRefreshToken = null
            )
        }
    }

    private fun initialState(): AuthUiState {
        val session = sessionStore.current()
        return if (session?.isComplete == true) {
            AuthUiState(step = AuthStep.READY, session = session, phone = session.phone.orEmpty(), countryCode = session.countryCode)
        } else {
            AuthUiState()
        }
    }

    class Factory(
        private val sessionStore: SecureSessionStore,
        private val authApi: AtherAuthApi,
        private val repository: AtherRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(AuthViewModel::class.java)) {
                return AuthViewModel(sessionStore, authApi, repository) as T
            }
            throw IllegalArgumentException("Unknown ViewModel: ${modelClass.name}")
        }
    }
}
