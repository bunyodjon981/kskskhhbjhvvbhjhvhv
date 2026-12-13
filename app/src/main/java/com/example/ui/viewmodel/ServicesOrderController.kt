package com.example.ui.viewmodel

import com.example.data.model.CommentOrderMode
import com.example.data.model.IgProfile
import com.example.data.model.IgSession
import com.example.data.model.IgUserItem
import com.example.data.model.OrderExecutionStatus
import com.example.data.model.PooledIgAccount
import com.example.data.model.ServicePackage
import com.example.data.model.ServiceType
import com.example.data.remote.InstagramApiException
import com.example.data.remote.InstagramUrlParser
import com.example.data.remote.formatSom
import com.example.data.repository.InstagramRepository
import com.example.util.safeRunCatching
import com.example.util.toUserFriendlyMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ServicesOrderController(
    private val repository: InstagramRepository,
    private val scope: CoroutineScope,
    private val getCurrentSession: () -> IgSession?,
    private val getBalanceForUser: (String) -> Long,
    private val updateBalanceForUser: (String, Long) -> Unit,
) {
    companion object {
        /**
         * Returns Pair(chargedSom, refundSom) proportionally for partial fulfillment.
         * Example: 5 items for 500 so'm with 1 completed -> charged = 100 so'm, refund = 400 so'm.
         */
        fun computeProratedRefund(
            totalPriceSom: Long,
            targetQuantity: Int,
            completedCount: Int,
        ): Pair<Long, Long> {
            if (targetQuantity <= 0 || completedCount <= 0) {
                return 0L to totalPriceSom.coerceAtLeast(0L)
            }
            if (completedCount >= targetQuantity) {
                return totalPriceSom.coerceAtLeast(0L) to 0L
            }
            val chargedSom = (totalPriceSom * completedCount.toLong()) / targetQuantity.toLong()
            val refundSom = (totalPriceSom - chargedSom).coerceAtLeast(0L)
            return chargedSom to refundSom
        }
    }

    private data class ActiveOrderRollback(
        val priceSom: Long,
        val mediaId: String,
        val shortCode: String,
        val likedAccounts: MutableList<PooledIgAccount> = mutableListOf(),
    )

    private val _state = MutableStateFlow(ServiceOrderUiState())
    val state: StateFlow<ServiceOrderUiState> = _state.asStateFlow()

    private var activeUserId: String? = null
    private val statesByUser = mutableMapOf<String, ServiceOrderUiState>()
    private val targetSearchJobsByUser = mutableMapOf<String, Job>()
    private val orderJobsByUser = mutableMapOf<String, Job>()
    private val activeRollbacksByUser = mutableMapOf<String, ActiveOrderRollback>()

    private val emojiPool = listOf(
        "❤️", "🔥", "👏", "😍", "👍", "✨", "💯", "🙌", "🎉", "🤩", "💥", "👌", "🫶", "🚀",
    )

    fun onActiveAccountChanged(userId: String?) {
        activeUserId = userId
        _state.value = if (userId != null) {
            statesByUser[userId] ?: ServiceOrderUiState()
        } else {
            ServiceOrderUiState()
        }
    }

    fun clearAccountState(userId: String) {
        targetSearchJobsByUser.remove(userId)?.cancel()
        orderJobsByUser.remove(userId)?.cancel()
        activeRollbacksByUser.remove(userId)
        statesByUser.remove(userId)
        if (activeUserId == userId) {
            _state.value = ServiceOrderUiState()
        }
    }

    private fun currentTargetUserId(): String? =
        getCurrentSession()?.userId ?: activeUserId

    private fun stateFor(userId: String): ServiceOrderUiState =
        statesByUser[userId] ?: ServiceOrderUiState()

    private fun isOrderActive(userId: String): Boolean =
        orderJobsByUser[userId]?.isActive == true

    private fun updateUserState(
        userId: String,
        transform: (ServiceOrderUiState) -> ServiceOrderUiState,
    ) {
        val next = transform(statesByUser[userId] ?: ServiceOrderUiState())
        statesByUser[userId] = next
        if (userId == activeUserId) {
            _state.value = next
        }
    }

    private fun setUserState(userId: String, next: ServiceOrderUiState) {
        statesByUser[userId] = next
        if (userId == activeUserId) {
            _state.value = next
        }
    }

    fun openService(type: ServiceType) {
        val userId = currentTargetUserId() ?: run {
            _state.value = ServiceOrderUiState(selectedServiceType = type)
            return
        }
        if (isOrderActive(userId)) {
            updateUserState(userId) { it.copy(selectedServiceType = type) }
            return
        }
        setUserState(userId, ServiceOrderUiState(selectedServiceType = type))
    }

    fun closeServiceDetail() {
        val userId = currentTargetUserId() ?: run {
            _state.value = ServiceOrderUiState()
            return
        }
        if (isOrderActive(userId)) return
        targetSearchJobsByUser.remove(userId)?.cancel()
        setUserState(userId, ServiceOrderUiState())
    }

    fun selectPackage(pkg: ServicePackage) {
        val userId = currentTargetUserId() ?: return
        if (isOrderActive(userId)) return
        val balance = getBalanceForUser(userId)
        if (balance < pkg.priceSom) {
            updateUserState(userId) {
                it.copy(
                    selectedPackage = null,
                    balanceError = "Mablag' yetarli emas (Balans: ${formatSom(balance)}, kerak: ${formatSom(pkg.priceSom)})",
                )
            }
            return
        }
        updateUserState(userId) {
            it.copy(
                selectedPackage = pkg,
                balanceError = null,
                targetInput = "",
                targetSearchMessage = null,
                foundMedia = null,
                autoSearchProfiles = emptyList(),
                selectedFollowTarget = null,
                commentMode = CommentOrderMode.AUTO_EMOJI,
                manualComments = List(pkg.quantity) { "" },
                executionStatus = OrderExecutionStatus.IDLE,
                statusMessage = "",
                completedCount = 0,
                targetCount = pkg.quantity,
                countdownSeconds = 0,
                canCancel = false,
            )
        }
    }

    fun clearSelectedPackage() {
        val userId = currentTargetUserId() ?: return
        if (isOrderActive(userId)) return
        targetSearchJobsByUser.remove(userId)?.cancel()
        val type = stateFor(userId).selectedServiceType
        setUserState(userId, ServiceOrderUiState(selectedServiceType = type))
    }

    fun updateTargetInput(input: String) {
        val userId = currentTargetUserId() ?: return
        if (isOrderActive(userId)) return
        updateUserState(userId) {
            it.copy(
                targetInput = input,
                targetSearchMessage = null,
                foundMedia = null,
                selectedFollowTarget = null,
                balanceError = null,
            )
        }
        if (stateFor(userId).selectedServiceType == ServiceType.FOLLOWERS) {
            triggerLiveFollowProfileSearch(userId, input)
        }
    }

    private fun triggerLiveFollowProfileSearch(userId: String, rawInput: String) {
        targetSearchJobsByUser.remove(userId)?.cancel()
        val trimmed = rawInput.trim()
        if (trimmed.length < 2) {
            updateUserState(userId) { it.copy(autoSearchProfiles = emptyList(), isSearchingTarget = false) }
            return
        }
        targetSearchJobsByUser[userId] = scope.launch {
            delay(400)
            updateUserState(userId) { it.copy(isSearchingTarget = true, targetSearchMessage = "Qidirilmoqda...") }
            val session = getCurrentSession()?.takeIf { it.userId == userId }
            val results = mutableListOf<IgUserItem>()

            val extracted = InstagramUrlParser.extractUsername(trimmed)
            if (extracted != null) {
                safeRunCatching {
                    repository.fetchTargetProfile(extracted, session)
                }.onSuccess { profile ->
                    results.add(
                        IgUserItem(
                            userId = profile.userId,
                            username = profile.username,
                            fullName = profile.fullName,
                            profilePicUrl = profile.profilePicUrl,
                            isVerified = profile.isVerified,
                            isPrivate = profile.isPrivate,
                        )
                    )
                }
            }

            if (session != null && !trimmed.contains("instagram.com", ignoreCase = true)) {
                safeRunCatching {
                    repository.searchUsers(trimmed.removePrefix("@"), session)
                }.onSuccess { searched ->
                    searched.forEach { u ->
                        if (results.none { it.userId == u.userId }) {
                            results.add(u)
                        }
                    }
                }
            }

            updateUserState(userId) {
                it.copy(
                    isSearchingTarget = false,
                    autoSearchProfiles = results.take(10),
                    targetSearchMessage = if (results.isEmpty()) "Profil topilmadi" else null,
                )
            }
        }
    }

    fun selectFollowUser(user: IgUserItem) {
        val userId = currentTargetUserId() ?: return
        targetSearchJobsByUser.remove(userId)?.cancel()
        updateUserState(userId) {
            it.copy(
                isSearchingTarget = true,
                targetInput = "@${user.username}",
                autoSearchProfiles = emptyList(),
                targetSearchMessage = "Profil tanlandi: @${user.username}",
            )
        }
        targetSearchJobsByUser[userId] = scope.launch {
            val session = getCurrentSession()?.takeIf { it.userId == userId }
            val profile = safeRunCatching {
                repository.fetchTargetProfile(user.username, session)
            }.getOrElse {
                IgProfile(
                    userId = user.userId,
                    username = user.username,
                    fullName = user.fullName,
                    biography = "",
                    profilePicUrl = user.profilePicUrl,
                    isVerified = user.isVerified,
                    isPrivate = user.isPrivate,
                    followersCount = 0,
                    followingCount = 0,
                    postsCount = 0,
                )
            }
            updateUserState(userId) {
                it.copy(
                    isSearchingTarget = false,
                    selectedFollowTarget = profile,
                    executionStatus = OrderExecutionStatus.TARGET_FOUND,
                    targetSearchMessage = "Profil topildi: @${profile.username}",
                )
            }
        }
    }

    fun searchVideoMedia() {
        val userId = currentTargetUserId() ?: return
        val url = stateFor(userId).targetInput.trim()
        if (url.isBlank()) {
            updateUserState(userId) { it.copy(targetSearchMessage = "Video havolasini kiriting") }
            return
        }
        targetSearchJobsByUser.remove(userId)?.cancel()
        targetSearchJobsByUser[userId] = scope.launch {
            updateUserState(userId) {
                it.copy(
                    isSearchingTarget = true,
                    foundMedia = null,
                    executionStatus = OrderExecutionStatus.SEARCHING_TARGET,
                    targetSearchMessage = "Video qidirilmoqda...",
                )
            }
            val session = getCurrentSession()?.takeIf { it.userId == userId }
            safeRunCatching {
                repository.resolveMediaTarget(url, session)
            }.onSuccess { media ->
                updateUserState(userId) {
                    it.copy(
                        isSearchingTarget = false,
                        foundMedia = media,
                        executionStatus = OrderExecutionStatus.TARGET_FOUND,
                        targetSearchMessage = "Video topildi",
                    )
                }
            }.onFailure { e ->
                updateUserState(userId) {
                    it.copy(
                        isSearchingTarget = false,
                        foundMedia = null,
                        executionStatus = OrderExecutionStatus.IDLE,
                        targetSearchMessage = e.toUserFriendlyMessage("Video topilmadi. Havolani tekshiring."),
                    )
                }
            }
        }
    }

    fun setCommentMode(mode: CommentOrderMode) {
        val userId = currentTargetUserId() ?: return
        if (isOrderActive(userId)) return
        updateUserState(userId) { it.copy(commentMode = mode) }
    }

    fun updateManualComment(index: Int, value: String) {
        val userId = currentTargetUserId() ?: return
        updateUserState(userId) { cur ->
            val mutable = cur.manualComments.toMutableList()
            if (index in mutable.indices) {
                mutable[index] = value
            }
            cur.copy(manualComments = mutable)
        }
    }

    fun startOrder() {
        val session = getCurrentSession() ?: return
        val userId = session.userId
        val pkg = stateFor(userId).selectedPackage ?: return
        if (isOrderActive(userId)) return

        when (pkg.serviceType) {
            ServiceType.VIDEO_LIKE -> startVideoLikeOrder(session, pkg)
            ServiceType.FOLLOWERS -> startFollowersOrder(session, pkg)
            ServiceType.COMMENTS -> startCommentsOrder(session, pkg)
        }
    }

    private fun startVideoLikeOrder(session: IgSession, pkg: ServicePackage) {
        val userId = session.userId
        val url = stateFor(userId).targetInput.trim()
        if (url.isBlank()) {
            updateUserState(userId) { it.copy(targetSearchMessage = "Video havolasini kiriting") }
            return
        }

        orderJobsByUser[userId] = scope.launch {
            var media = stateFor(userId).foundMedia
            if (media == null) {
                updateUserState(userId) {
                    it.copy(
                        isSearchingTarget = true,
                        executionStatus = OrderExecutionStatus.SEARCHING_TARGET,
                        targetSearchMessage = "Video qidirilmoqda...",
                    )
                }
                media = safeRunCatching {
                    repository.resolveMediaTarget(url, session)
                }.getOrElse { e ->
                    updateUserState(userId) {
                        it.copy(
                            isSearchingTarget = false,
                            executionStatus = OrderExecutionStatus.FAILED,
                            targetSearchMessage = e.toUserFriendlyMessage("Video topilmadi"),
                        )
                    }
                    return@launch
                }
                updateUserState(userId) {
                    it.copy(
                        isSearchingTarget = false,
                        foundMedia = media,
                        executionStatus = OrderExecutionStatus.TARGET_FOUND,
                        targetSearchMessage = "Video topildi",
                    )
                }
            }

            val nextBalance = safeRunCatching {
                repository.deductUserBalance(userId, pkg.priceSom)
            }.getOrElse { e ->
                updateUserState(userId) {
                    it.copy(
                        executionStatus = OrderExecutionStatus.FAILED,
                        balanceError = e.toUserFriendlyMessage("Mablag' yetarli emas"),
                    )
                }
                return@launch
            }
            updateBalanceForUser(userId, nextBalance)
            repository.recordOrderCreated()

            val rollback = ActiveOrderRollback(
                priceSom = pkg.priceSom,
                mediaId = media.mediaId,
                shortCode = media.shortCode,
            )
            activeRollbacksByUser[userId] = rollback

            updateUserState(userId) {
                it.copy(
                    executionStatus = OrderExecutionStatus.RUNNING,
                    statusMessage = "Like bosilmoqda...",
                    completedCount = 0,
                    targetCount = pkg.quantity,
                    countdownSeconds = 0,
                    canCancel = true,
                    isCancelling = false,
                )
            }

            try {
                val pool = safeRunCatching {
                    repository.getCombinedWorkerPool(session, includeSelfLast = true)
                }.getOrDefault(emptyList())
                val attemptedIds = HashSet<String>()
                var completed = 0
                var alreadyLikedCount = 0
                var lastErrorMsg: String? = null

                for (pooled in pool) {
                    if (!isActive || completed >= pkg.quantity) break
                    if (!attemptedIds.add(pooled.userId)) continue

                    for (sec in 5 downTo 1) {
                        if (!isActive) break
                        updateUserState(userId) {
                            it.copy(
                                countdownSeconds = sec,
                                statusMessage = "Like bosilmoqda ($completed/${pkg.quantity}) • ${sec}s",
                            )
                        }
                        repeat(5) {
                            if (!isActive) return@repeat
                            delay(200)
                        }
                    }
                    if (!isActive) break
                    updateUserState(userId) { it.copy(countdownSeconds = 0) }

                    val likeRes = safeRunCatching {
                        repository.likeMediaStateless(media.mediaId, media.shortCode, pooled.toIgSession())
                    }
                    if (likeRes.isSuccess) {
                        val newlyLiked = likeRes.getOrDefault(false)
                        if (newlyLiked) {
                            rollback.likedAccounts.add(pooled)
                            completed++
                            updateUserState(userId) {
                                it.copy(
                                    completedCount = completed,
                                    statusMessage = "Like bosilmoqda ($completed/${pkg.quantity})",
                                )
                            }
                        } else {
                            alreadyLikedCount++
                            updateUserState(userId) {
                                it.copy(statusMessage = "@${pooled.username} avval like bosgan — boshqa hisob qidirilmoqda...")
                            }
                        }
                    } else {
                        val rawErr = likeRes.exceptionOrNull()
                        lastErrorMsg = rawErr?.toUserFriendlyMessage("Like bosishda xatolik")
                        val err = rawErr as? InstagramApiException
                        if (err?.isChallengeOrExpired == true && pooled.userId != userId) {
                            repository.markPooledAccountInactive(pooled.userId)
                        }
                    }
                }

                if (!isActive) return@launch

                if (completed >= pkg.quantity) {
                    repository.recordOrderCompleted()
                    activeRollbacksByUser.remove(userId)
                    updateUserState(userId) {
                        it.copy(
                            executionStatus = OrderExecutionStatus.COMPLETED,
                            statusMessage = "Like bosilib tayyor! Buyurtma bajarildi.",
                            completedCount = completed,
                            countdownSeconds = 0,
                            canCancel = false,
                        )
                    }
                } else if (completed > 0) {
                    // Partial fulfillment: keep completed likes and refund only the unfulfilled portion
                    activeRollbacksByUser.remove(userId)
                    repository.recordOrderCompleted()
                    val (chargedSom, refundSom) = computeProratedRefund(pkg.priceSom, pkg.quantity, completed)
                    if (refundSom > 0L) {
                        val refunded = safeRunCatching {
                            repository.refundUserBalance(userId, refundSom)
                        }.getOrElse { getBalanceForUser(userId) }
                        updateBalanceForUser(userId, refunded)
                    }
                    updateUserState(userId) {
                        it.copy(
                            executionStatus = OrderExecutionStatus.COMPLETED,
                            statusMessage = "$completed/${pkg.quantity} ta like bosildi (${formatSom(chargedSom)} yechildi, qolgan ${formatSom(refundSom)} hisobingizga qaytarildi).",
                            completedCount = completed,
                            countdownSeconds = 0,
                            canCancel = false,
                        )
                    }
                } else {
                    activeRollbacksByUser.remove(userId)
                    val refunded = safeRunCatching {
                        repository.refundUserBalance(userId, pkg.priceSom)
                    }.getOrElse { getBalanceForUser(userId) }
                    updateBalanceForUser(userId, refunded)
                    if (lastErrorMsg != null) {
                        updateUserState(userId) {
                            it.copy(
                                executionStatus = OrderExecutionStatus.FAILED,
                                statusMessage = "$lastErrorMsg. Mablag'ingiz qaytarildi.",
                                completedCount = 0,
                                countdownSeconds = 0,
                                canCancel = false,
                            )
                        }
                    } else {
                        updateUserState(userId) {
                            it.copy(
                                executionStatus = OrderExecutionStatus.COOLDOWN_24H,
                                statusMessage = if (alreadyLikedCount > 0) {
                                    "Mavjud hisoblar allaqachon like bosgan ($alreadyLikedCount ta). Mablag'ingiz qaytarildi."
                                } else {
                                    "Faol hisoblar topilmadi, mablag'ingiz qaytarildi. 24 soatdan keyin urinib ko'ring."
                                },
                                completedCount = 0,
                                countdownSeconds = 0,
                                canCancel = false,
                            )
                        }
                    }
                }
            } catch (_: CancellationException) {
                // Cancel button handles rollback/refund via cancelActiveOrder()
            } catch (e: Exception) {
                undoRollbackLikes(userId)
                val refunded = safeRunCatching {
                    repository.refundUserBalance(userId, pkg.priceSom)
                }.getOrElse { getBalanceForUser(userId) }
                updateBalanceForUser(userId, refunded)
                updateUserState(userId) {
                    it.copy(
                        executionStatus = OrderExecutionStatus.FAILED,
                        statusMessage = "${e.toUserFriendlyMessage("Buyurtmada xatolik")}. Mablag'ingiz qaytarildi.",
                        countdownSeconds = 0,
                        canCancel = false,
                    )
                }
            }
        }
    }

    fun cancelActiveOrder() {
        val userId = currentTargetUserId() ?: return
        val job = orderJobsByUser[userId]
        if (job?.isActive != true) return
        val rollback = activeRollbacksByUser.remove(userId)

        job.cancel()
        scope.launch {
            updateUserState(userId) {
                it.copy(
                    isCancelling = true,
                    canCancel = false,
                    countdownSeconds = 0,
                    statusMessage = "Buyurtma bekor qilinmoqda, bosilgan likelar qaytarilmoqda...",
                )
            }
            withContext(NonCancellable) {
                if (rollback != null) {
                    for (acc in rollback.likedAccounts.toList()) {
                        safeRunCatching {
                            repository.unlikeMediaStateless(
                                rollback.mediaId,
                                rollback.shortCode,
                                acc.toIgSession(),
                            )
                        }
                    }
                    if (rollback.priceSom > 0L) {
                        val refunded = safeRunCatching {
                            repository.refundUserBalance(userId, rollback.priceSom)
                        }.getOrElse { getBalanceForUser(userId) }
                        updateBalanceForUser(userId, refunded)
                    }
                }
            }
            updateUserState(userId) {
                it.copy(
                    isCancelling = false,
                    executionStatus = OrderExecutionStatus.CANCELLED,
                    completedCount = 0,
                    statusMessage = "Buyurtma bekor qilindi va mablag'ingiz hisobga qaytarildi.",
                )
            }
        }
    }

    private suspend fun undoRollbackLikes(userId: String) {
        val rollback = activeRollbacksByUser.remove(userId) ?: return
        withContext(NonCancellable) {
            for (acc in rollback.likedAccounts.toList()) {
                safeRunCatching {
                    repository.unlikeMediaStateless(rollback.mediaId, rollback.shortCode, acc.toIgSession())
                }
            }
        }
    }

    private fun startFollowersOrder(session: IgSession, pkg: ServicePackage) {
        val userId = session.userId
        val input = stateFor(userId).targetInput.trim()

        orderJobsByUser[userId] = scope.launch {
            val target = stateFor(userId).selectedFollowTarget ?: run {
                val username = InstagramUrlParser.extractUsername(input)
                if (username == null) {
                    updateUserState(userId) { it.copy(targetSearchMessage = "Instagram username yoki havolasini tanlang") }
                    return@launch
                }
                updateUserState(userId) { it.copy(isSearchingTarget = true, targetSearchMessage = "Profil qidirilmoqda...") }
                val fetched = safeRunCatching {
                    repository.fetchTargetProfile(username, session)
                }.getOrElse {
                    updateUserState(userId) {
                        it.copy(isSearchingTarget = false, targetSearchMessage = "Profil topilmadi")
                    }
                    return@launch
                }
                updateUserState(userId) { it.copy(isSearchingTarget = false, selectedFollowTarget = fetched) }
                fetched
            }

            if (target.userId.isBlank()) {
                updateUserState(userId) { it.copy(targetSearchMessage = "Profil ID aniqlanmadi") }
                return@launch
            }

            val nextBalance = safeRunCatching {
                repository.deductUserBalance(userId, pkg.priceSom)
            }.getOrElse { e ->
                updateUserState(userId) {
                    it.copy(
                        executionStatus = OrderExecutionStatus.FAILED,
                        balanceError = e.toUserFriendlyMessage("Mablag' yetarli emas"),
                    )
                }
                return@launch
            }
            updateBalanceForUser(userId, nextBalance)
            repository.recordOrderCreated()

            updateUserState(userId) {
                it.copy(
                    executionStatus = OrderExecutionStatus.RUNNING,
                    statusMessage = "@${target.username} uchun obunachilar yig'ilmoqda...",
                    completedCount = 0,
                    targetCount = pkg.quantity,
                    countdownSeconds = 0,
                    canCancel = false,
                )
            }

            var completed = 0
            try {
                val pool = safeRunCatching {
                    repository.getCombinedWorkerPool(session, includeSelfLast = true)
                }.getOrDefault(emptyList())
                val alreadyUsedLocally = repository.getUsedFollowerIds(target.userId)
                var alreadyFollowingCount = 0
                var lastErrorMsg: String? = null

                for (pooled in pool) {
                    if (!isActive || completed >= pkg.quantity) break
                    if (pooled.userId == target.userId) continue

                    val pooledSession = pooled.toIgSession()
                    val status = safeRunCatching {
                        repository.checkFriendshipStateless(target.userId, pooledSession)
                    }.getOrNull()

                    if (status != null) {
                        if (status.following || status.outgoingRequest) {
                            alreadyFollowingCount++
                            repository.recordUsedFollower(target.userId, pooled.userId)
                            updateUserState(userId) {
                                it.copy(
                                    statusMessage = "@${pooled.username} allaqachon obuna — boshqa hisob topilmoqda...",
                                )
                            }
                            continue
                        }
                    } else if (pooled.userId in alreadyUsedLocally) {
                        // Only rely on local cooldown when live friendship status couldn't be verified
                        alreadyFollowingCount++
                        continue
                    }

                    for (sec in 5 downTo 1) {
                        if (!isActive) break
                        updateUserState(userId) {
                            it.copy(
                                countdownSeconds = sec,
                                statusMessage = "Obuna qilinmoqda ($completed/${pkg.quantity}) • ${sec}s",
                            )
                        }
                        repeat(5) {
                            if (!isActive) return@repeat
                            delay(200)
                        }
                    }
                    if (!isActive) break
                    updateUserState(userId) { it.copy(countdownSeconds = 0) }

                    val followRes = safeRunCatching {
                        repository.followUserStateless(target.userId, target.username, pooledSession)
                    }
                    if (followRes.isSuccess) {
                        val followStatus = followRes.getOrThrow()
                        repository.recordUsedFollower(target.userId, pooled.userId)
                        if (followStatus.alreadyFollowingBefore) {
                            alreadyFollowingCount++
                            updateUserState(userId) {
                                it.copy(
                                    statusMessage = "@${pooled.username} allaqachon obuna — boshqa hisob topilmoqda...",
                                )
                            }
                            continue
                        }
                        completed++
                        updateUserState(userId) {
                            it.copy(
                                completedCount = completed,
                                statusMessage = "Obuna bo'lindi ($completed/${pkg.quantity})",
                            )
                        }
                    } else {
                        val rawErr = followRes.exceptionOrNull()
                        lastErrorMsg = rawErr?.toUserFriendlyMessage("Obuna bo'lishda xatolik")
                        val fErr = rawErr as? InstagramApiException
                        if (fErr?.isChallengeOrExpired == true && pooled.userId != userId) {
                            repository.markPooledAccountInactive(pooled.userId)
                        }
                    }
                }

                if (!isActive) return@launch

                if (completed >= pkg.quantity) {
                    repository.recordOrderCompleted()
                    updateUserState(userId) {
                        it.copy(
                            executionStatus = OrderExecutionStatus.COMPLETED,
                            statusMessage = "Obuna yig'ilib tayyor! Buyurtma bajarildi.",
                            completedCount = completed,
                            countdownSeconds = 0,
                        )
                    }
                } else if (completed > 0) {
                    // Partial fulfillment: even 1 new follower succeeds and charges only for 1
                    repository.recordOrderCompleted()
                    val (chargedSom, refundSom) = computeProratedRefund(pkg.priceSom, pkg.quantity, completed)
                    if (refundSom > 0L) {
                        val refunded = safeRunCatching {
                            repository.refundUserBalance(userId, refundSom)
                        }.getOrElse { getBalanceForUser(userId) }
                        updateBalanceForUser(userId, refunded)
                    }
                    updateUserState(userId) {
                        it.copy(
                            executionStatus = OrderExecutionStatus.COMPLETED,
                            statusMessage = "$completed/${pkg.quantity} ta obuna bajarildi (${formatSom(chargedSom)} yechildi, qolgan ${formatSom(refundSom)} hisobingizga qaytarildi).",
                            completedCount = completed,
                            countdownSeconds = 0,
                        )
                    }
                } else {
                    val refunded = safeRunCatching {
                        repository.refundUserBalance(userId, pkg.priceSom)
                    }.getOrElse { getBalanceForUser(userId) }
                    updateBalanceForUser(userId, refunded)
                    if (lastErrorMsg != null) {
                        updateUserState(userId) {
                            it.copy(
                                executionStatus = OrderExecutionStatus.FAILED,
                                statusMessage = "$lastErrorMsg. Mablag'ingiz qaytarildi.",
                                countdownSeconds = 0,
                            )
                        }
                    } else if (alreadyFollowingCount > 0) {
                        updateUserState(userId) {
                            it.copy(
                                executionStatus = OrderExecutionStatus.COOLDOWN_24H,
                                statusMessage = "Mavjud hisoblar allaqachon obuna bo'lgan ($alreadyFollowingCount ta). 24 soatdan keyin urinib ko'ring. Mablag'ingiz qaytarildi.",
                                countdownSeconds = 0,
                            )
                        }
                    } else {
                        updateUserState(userId) {
                            it.copy(
                                executionStatus = OrderExecutionStatus.FAILED,
                                statusMessage = "Obuna uchun boshqa faol hisob topilmadi. Mablag'ingiz qaytarildi.",
                                countdownSeconds = 0,
                            )
                        }
                    }
                }
            } catch (_: CancellationException) {
                withContext(NonCancellable) {
                    val (_, refundSom) = computeProratedRefund(pkg.priceSom, pkg.quantity, completed)
                    if (refundSom > 0L) {
                        val refunded = safeRunCatching {
                            repository.refundUserBalance(userId, refundSom)
                        }.getOrElse { getBalanceForUser(userId) }
                        updateBalanceForUser(userId, refunded)
                    }
                }
            } catch (e: Exception) {
                val (_, refundSom) = computeProratedRefund(pkg.priceSom, pkg.quantity, completed)
                if (refundSom > 0L) {
                    val refunded = safeRunCatching {
                        repository.refundUserBalance(userId, refundSom)
                    }.getOrElse { getBalanceForUser(userId) }
                    updateBalanceForUser(userId, refunded)
                }
                updateUserState(userId) {
                    it.copy(
                        executionStatus = if (completed > 0) OrderExecutionStatus.COMPLETED else OrderExecutionStatus.FAILED,
                        statusMessage = "${e.toUserFriendlyMessage("Buyurtmada xatolik")}. Qolgan mablag' qaytarildi.",
                        countdownSeconds = 0,
                    )
                }
            }
        }
    }

    private fun startCommentsOrder(session: IgSession, pkg: ServicePackage) {
        val userId = session.userId
        val snapshot = stateFor(userId)
        val url = snapshot.targetInput.trim()
        if (url.isBlank()) {
            updateUserState(userId) { it.copy(targetSearchMessage = "Video havolasini kiriting") }
            return
        }
        val commentsToSend = if (snapshot.commentMode == CommentOrderMode.MANUAL) {
            val entered = snapshot.manualComments.map { it.trim() }
            if (entered.size < pkg.quantity || entered.any { it.isBlank() }) {
                updateUserState(userId) { it.copy(targetSearchMessage = "Barcha ${pkg.quantity} ta izoh maydonini to'ldiring") }
                return
            }
            entered.take(pkg.quantity)
        } else {
            val used = HashSet<String>()
            List(pkg.quantity) {
                var candidate = ""
                for (attempt in 0 until 12) {
                    val count = (3..7).random()
                    val generated = (1..count).joinToString("") { emojiPool.random() }
                    candidate = generated
                    if (generated !in used) break
                }
                used.add(candidate)
                candidate
            }
        }

        orderJobsByUser[userId] = scope.launch {
            var media = stateFor(userId).foundMedia
            if (media == null) {
                updateUserState(userId) {
                    it.copy(
                        isSearchingTarget = true,
                        executionStatus = OrderExecutionStatus.SEARCHING_TARGET,
                        targetSearchMessage = "Video qidirilmoqda...",
                    )
                }
                media = safeRunCatching {
                    repository.resolveMediaTarget(url, session)
                }.getOrElse { e ->
                    updateUserState(userId) {
                        it.copy(
                            isSearchingTarget = false,
                            executionStatus = OrderExecutionStatus.FAILED,
                            targetSearchMessage = e.toUserFriendlyMessage("Video topilmadi"),
                        )
                    }
                    return@launch
                }
                updateUserState(userId) {
                    it.copy(
                        isSearchingTarget = false,
                        foundMedia = media,
                        executionStatus = OrderExecutionStatus.TARGET_FOUND,
                        targetSearchMessage = "Video topildi",
                    )
                }
            }

            val nextBalance = safeRunCatching {
                repository.deductUserBalance(userId, pkg.priceSom)
            }.getOrElse { e ->
                updateUserState(userId) {
                    it.copy(
                        executionStatus = OrderExecutionStatus.FAILED,
                        balanceError = e.toUserFriendlyMessage("Mablag' yetarli emas"),
                    )
                }
                return@launch
            }
            updateBalanceForUser(userId, nextBalance)
            repository.recordOrderCreated()

            updateUserState(userId) {
                it.copy(
                    executionStatus = OrderExecutionStatus.RUNNING,
                    statusMessage = "Izohlar yuborilmoqda...",
                    completedCount = 0,
                    targetCount = pkg.quantity,
                    countdownSeconds = 0,
                    canCancel = false,
                )
            }

            var completed = 0
            try {
                val pool = safeRunCatching {
                    repository.getCombinedWorkerPool(session, includeSelfLast = true)
                }.getOrDefault(emptyList()).toMutableList()

                if (pool.isEmpty()) {
                    val refunded = safeRunCatching {
                        repository.refundUserBalance(userId, pkg.priceSom)
                    }.getOrElse { getBalanceForUser(userId) }
                    updateBalanceForUser(userId, refunded)
                    updateUserState(userId) {
                        it.copy(
                            executionStatus = OrderExecutionStatus.FAILED,
                            statusMessage = "Faol hisoblar topilmadi. Mablag'ingiz qaytarildi.",
                        )
                    }
                    return@launch
                }

                var poolIdx = 0
                var consecutiveFailures = 0
                var lastErrorMsg: String? = null

                while (isActive && completed < pkg.quantity && pool.isNotEmpty()) {
                    val pooled = pool[poolIdx % pool.size]
                    poolIdx++

                    for (sec in 5 downTo 1) {
                        if (!isActive) break
                        updateUserState(userId) {
                            it.copy(
                                countdownSeconds = sec,
                                statusMessage = "Izoh yozilmoqda ($completed/${pkg.quantity}) • ${sec}s",
                            )
                        }
                        repeat(5) {
                            if (!isActive) return@repeat
                            delay(200)
                        }
                    }
                    if (!isActive) break
                    updateUserState(userId) { it.copy(countdownSeconds = 0) }

                    val commentText = commentsToSend[completed]
                    val res = safeRunCatching {
                        repository.commentOnMediaStateless(
                            media.mediaId,
                            media.shortCode,
                            commentText,
                            pooled.toIgSession(),
                        )
                    }
                    if (res.isSuccess) {
                        consecutiveFailures = 0
                        completed++
                        updateUserState(userId) {
                            it.copy(
                                completedCount = completed,
                                statusMessage = "Izoh yozilmoqda ($completed/${pkg.quantity})",
                            )
                        }
                    } else {
                        consecutiveFailures++
                        val rawErr = res.exceptionOrNull()
                        val err = rawErr as? InstagramApiException
                        lastErrorMsg = rawErr?.toUserFriendlyMessage("Izoh yuborish to'xtadi")
                        if (err?.isChallengeOrExpired == true) {
                            if (pooled.userId != userId) {
                                repository.markPooledAccountInactive(pooled.userId)
                            }
                            pool.removeAll { it.userId == pooled.userId }
                        }
                        val maxRetries = (pool.size * 3).coerceAtLeast(3)
                        if (pool.isEmpty() || consecutiveFailures >= maxRetries) {
                            break
                        }
                    }
                }

                if (!isActive) return@launch

                if (completed >= pkg.quantity) {
                    repository.recordOrderCompleted()
                    updateUserState(userId) {
                        it.copy(
                            executionStatus = OrderExecutionStatus.COMPLETED,
                            statusMessage = "Barcha izohlar muvaffaqiyatli yuborildi!",
                            completedCount = completed,
                            countdownSeconds = 0,
                        )
                    }
                } else if (completed > 0) {
                    repository.recordOrderCompleted()
                    val (chargedSom, refundSom) = computeProratedRefund(pkg.priceSom, pkg.quantity, completed)
                    if (refundSom > 0L) {
                        val refunded = safeRunCatching {
                            repository.refundUserBalance(userId, refundSom)
                        }.getOrElse { getBalanceForUser(userId) }
                        updateBalanceForUser(userId, refunded)
                    }
                    updateUserState(userId) {
                        it.copy(
                            executionStatus = OrderExecutionStatus.COMPLETED,
                            statusMessage = "$completed/${pkg.quantity} ta izoh yuborildi (${formatSom(chargedSom)} yechildi, qolgan ${formatSom(refundSom)} hisobingizga qaytarildi).",
                            completedCount = completed,
                            countdownSeconds = 0,
                        )
                    }
                } else {
                    val refunded = safeRunCatching {
                        repository.refundUserBalance(userId, pkg.priceSom)
                    }.getOrElse { getBalanceForUser(userId) }
                    updateBalanceForUser(userId, refunded)
                    val reasonPrefix = lastErrorMsg ?: "Izoh yuborish to'xtadi"
                    updateUserState(userId) {
                        it.copy(
                            executionStatus = OrderExecutionStatus.FAILED,
                            statusMessage = "$reasonPrefix. Mablag'ingiz qaytarildi.",
                            countdownSeconds = 0,
                        )
                    }
                }
            } catch (_: CancellationException) {
                withContext(NonCancellable) {
                    val (_, refundSom) = computeProratedRefund(pkg.priceSom, pkg.quantity, completed)
                    if (refundSom > 0L) {
                        val refunded = safeRunCatching {
                            repository.refundUserBalance(userId, refundSom)
                        }.getOrElse { getBalanceForUser(userId) }
                        updateBalanceForUser(userId, refunded)
                    }
                }
            } catch (e: Exception) {
                val (_, refundSom) = computeProratedRefund(pkg.priceSom, pkg.quantity, completed)
                if (refundSom > 0L) {
                    val refunded = safeRunCatching {
                        repository.refundUserBalance(userId, refundSom)
                    }.getOrElse { getBalanceForUser(userId) }
                    updateBalanceForUser(userId, refunded)
                }
                updateUserState(userId) {
                    it.copy(
                        executionStatus = if (completed > 0) OrderExecutionStatus.COMPLETED else OrderExecutionStatus.FAILED,
                        statusMessage = "${e.toUserFriendlyMessage("Izoh yuborishda xatolik")}. Qolgan mablag' qaytarildi.",
                        countdownSeconds = 0,
                    )
                }
            }
        }
    }
}
