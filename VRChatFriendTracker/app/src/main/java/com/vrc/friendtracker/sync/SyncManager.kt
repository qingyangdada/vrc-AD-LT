package com.vrc.friendtracker.sync

import com.vrc.friendtracker.data.api.VrChatApiService
import com.vrc.friendtracker.data.api.Network
import com.vrc.friendtracker.data.api.dto.LimitedUserDto
import com.vrc.friendtracker.data.api.dto.PublicProfileDto
import com.vrc.friendtracker.data.api.dto.UserDto
import com.vrc.friendtracker.data.api.dto.UserNoteDto
import com.vrc.friendtracker.data.db.AppDatabase
import com.vrc.friendtracker.data.db.FriendDao
import com.vrc.friendtracker.data.db.FriendEntity
import com.vrc.friendtracker.data.db.HistoryDao
import com.vrc.friendtracker.data.db.HistoryEventEntity
import com.vrc.friendtracker.data.db.HistoryType
import com.vrc.friendtracker.data.db.WorldDao
import com.vrc.friendtracker.data.db.WorldEntity
import com.vrc.friendtracker.data.repo.SettingsRepo
import com.vrc.friendtracker.data.security.TokenStore
import com.vrc.friendtracker.util.InstanceUtil
import com.vrc.friendtracker.util.TimeUtil
import com.vrc.friendtracker.util.TrustRank
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import androidx.room.withTransaction
import retrofit2.HttpException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

sealed class SyncOutcome {
    data class Done(val friendCount: Int, val changeCount: Int) : SyncOutcome()
    object AuthExpired : SyncOutcome()
    data class Failed(val message: String) : SyncOutcome()
}

/**
 * Fetches the friend list from VRChat, diffs it against the local database and
 * records history events (bio / trust rank / status / room changes).
 *
 * The sync has two modes:
 *  - light: friends list only (fast polling, ~2 requests per run)
 *  - full: + session validation + world info + rotating full-profile refresh
 *    (the friends-list endpoint always returns empty tags, so trust ranks can
 *    only be derived from full profiles via GET /users/{id})
 */
class SyncManager(
    private val database: AppDatabase,
    private val api: VrChatApiService,
    private val friendDao: FriendDao,
    private val historyDao: HistoryDao,
    private val worldDao: WorldDao,
    private val settingsRepo: SettingsRepo,
    private val tokenStore: TokenStore,
) {

    /** Presence REST calls must remain quick; detail work runs on its own
     *  scope/mutex so a slow profile or world response cannot delay the next
     *  friend-list tick. */
    /** Bounded parallelism for optional world/profile requests. A low cap
     *  keeps the 5s poll fast without bursting VRChat into a rate-limit ban. */
    private val DETAIL_FETCH_CONCURRENCY = 3

    private val mutex = Mutex()
    private val detailMutex = Mutex()
    private val detailScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val detailRequests = Channel<DetailRequest>(Channel.UNLIMITED)
    private val profileFetchPermits = Semaphore(DETAIL_FETCH_CONCURRENCY)
    private val inFlightProfiles = ConcurrentHashMap.newKeySet<String>()
    /** Recently failed profile ids stay out of the head of the queue for a
     *  short time, otherwise one broken avatar would starve everyone below it. */
    private val profileRetryAfter = ConcurrentHashMap<String, Long>()
    /** Short in-memory cooldown per friend/transition so VRChat presence
     *  flapping (offline/online/room toggling within seconds) cannot produce
     *  a burst of duplicate history events and duplicate alerts. */
    private val flapCooldowns = ConcurrentHashMap<String, Long>()
    private val EVENT_FLAP_MS = 60_000L

    /** Consecutive light polls a still-"online" friend was missing from the
     *  online list. Two misses are required before flipping them offline so a
     *  single partial/flaky response cannot produce a false "went offline". */
    private val missingOnlineStreak = ConcurrentHashMap<String, Int>()
    private val MISSING_OFFLINE_STRIKES = 2

    /** The 5s poll stays cheap (friends list only), but every
     *  [PROFILE_BACKFILL_EVERY_TICKS] cycles a few profiles (2 requests each)
     *  are fetched in the background, so missing avatars, bios and pronouns of
     *  the whole friend list fill in without a manual refresh. */
    private val PROFILE_BACKFILL_EVERY_TICKS = 12
    private val PROFILE_BACKFILL_BATCH = 5
    private var lightTicks = 0
    private var lastBackgroundDetailAt = 0L
    @Volatile
    private var profileBootstrapQueued = false
    private var lastBootstrapAttemptAt = 0L

    private data class DetailRequest(
        val limit: Int,
        val forceAll: Boolean,
        val includeNotes: Boolean,
        val includeWatched: Boolean,
        val reason: String,
    )

    init {
        detailScope.launch {
            for (request in detailRequests) {
                if (tokenStore.authToken == null) continue
                detailMutex.withLock {
                    val started = System.currentTimeMillis()
                    try {
                        if (request.includeNotes) syncUserNotes()
                        // Only fill worlds for friends that are online now.
                        refreshWorlds(limit = if (request.forceAll) 20 else 5)
                        val fetched = refreshProfiles(
                            limit = request.limit,
                            forceAll = request.forceAll,
                        )
                        if (request.includeWatched && !request.forceAll) refreshWatchedFriends()
                        if (request.forceAll) {
                            val remaining = friendDao.getAll().count { it.profileCheckedAt <= 0L }
                            if (remaining == 0) {
                                settingsRepo.setProfileBootstrapDone(true)
                            }
                            settingsRepo.logDiagnostic(
                                "SYNC",
                                "PROFILE: 初始化完成，资料 $fetched 位，剩余 $remaining 位，用时 " +
                                    (System.currentTimeMillis() - started) + "ms",
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        settingsRepo.logDiagnostic(
                            "SYNC",
                            "PROFILE: " + request.reason + " 队列失败: " +
                                (e.message ?: e.javaClass.simpleName),
                        )
                    } finally {
                        if (request.forceAll) profileBootstrapQueued = false
                    }
                }
            }
        }
    }

    suspend fun syncOnce(light: Boolean = false, forceOffline: Boolean = false): SyncOutcome {
        if (tokenStore.authToken == null) {
            settingsRepo.logDiagnostic("SYNC", "无 auth token，判定会话失效")
            return SyncOutcome.AuthExpired
        }
        return runHandled { performSync(light = light, forceOffline = forceOffline) }
    }

    /** Cheap tick for the real-time monitor service: online-friends list plus
     *  a profile confirm for reminder-enabled friends that just left the list
     *  (so their "went offline" change is recorded immediately). */
    suspend fun syncMonitorTick(): SyncOutcome {
        if (tokenStore.authToken == null) {
            settingsRepo.logDiagnostic("SYNC", "无 auth token，判定会话失效")
            return SyncOutcome.AuthExpired
        }
        return runHandled {
            val online = fetchAllFriends(offline = false)
            val onlineIds = HashSet<String>()
            for (dto in online) {
                onlineIds.add(dto.id)
            }
            applySnapshots(online.map { Snapshot.fromLimited(it) }, tagsAuthoritative = false)
            // Presence absence is enough; profile/world enrichment is queued
            // separately so this monitor tick stays cheap and predictable.
            markMissingOffline(onlineIds)
            scheduleBackgroundDetail(
                limit = 2,
                reason = "monitor",
            )
            0
        }
    }

    /** Applies one push event without waiting for the next REST tick. Unknown
     *  event shapes are ignored; the 5s poll remains the source of truth. */
    suspend fun handlePipelineEvent(type: String, content: JsonObject) {
        if (tokenStore.authToken == null) return
        val event = type.lowercase()
        if (!event.startsWith("friend-")) return

        val userObj = content["user"] as? JsonObject ?: content
        val id = userObj.string("id")
            ?: content.string("userId")
            ?: content.string("id")
            ?: return
        if (event == "friend-delete") {
            mutex.withLock {
                friendDao.deleteById(id)
                historyDao.deleteForFriend(id)
            }
            settingsRepo.logDiagnostic("PIPE", "好友已删除: $id")
            return
        }

        val dto = runCatching {
            Network.json.decodeFromJsonElement(LimitedUserDto.serializer(), userObj)
        }.getOrNull()
        val existing = friendDao.getById(id)
        if (dto == null && existing == null) return
        val location = content.string("location") ?: dto?.location
        val offline = event == "friend-offline" || location == "offline"
        val online = event == "friend-online"
        val base = if (dto != null) {
            Snapshot.fromLimited(dto.copy(id = dto.id.ifBlank { id }))
        } else {
            Snapshot.fromExisting(existing!!)
        }
        val snapshot = base.copy(
            id = id,
            displayName = base.displayName.ifBlank { existing?.displayName ?: id },
            location = if (offline) "offline" else location ?: base.location,
            isOnlineOverride = when {
                offline -> false
                online -> true
                else -> null
            },
        )
        val changes = mutex.withLock { applySnapshots(listOf(snapshot), tagsAuthoritative = false) }
        if (changes > 0) {
            val name = existing?.displayName ?: dto?.displayName ?: id
            settingsRepo.logDiagnostic("PIPE", "$event: $name")
            scheduleBackgroundDetail(limit = 1, reason = "pipeline")
        }
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    /** Shared result handling for every sync flavour. */
    private suspend fun runHandled(block: suspend () -> Int): SyncOutcome =
        mutex.withLock {
            try {
                block()
                val count = friendDao.count()
                settingsRepo.setLastSyncAt(System.currentTimeMillis())
                settingsRepo.setLastSyncError(null)
                SyncOutcome.Done(count, 0)
            } catch (e: HttpException) {
                val url = e.response()?.raw()?.request?.url?.toString() ?: "?"
                settingsRepo.logDiagnostic("SYNC", "HTTP ${e.code()} on $url")
                when (e.code()) {
                    401 -> {
                        // One endpoint answering 401 does not always mean the
                        // session is gone (cookie rotation, transient auth
                        // hiccup). Probe /auth/user with the stored cookie
                        // before sending the user back to the login screen.
                        if (sessionProbeAlive()) {
                            settingsRepo.logDiagnostic("SYNC", "401 但 /auth/user 仍有效，保留会话并重试")
                            settingsRepo.setLastSyncError("本次请求失败，会话仍有效，稍后自动重试")
                            SyncOutcome.Failed("请求失败，稍后重试")
                        } else {
                            settingsRepo.logDiagnostic("SYNC", "会话被接口拒绝 -> 需要重新登录")
                            SyncOutcome.AuthExpired
                        }
                    }
                    429 -> {
                        settingsRepo.setLastSyncError("接口限流：请求过于频繁，已自动暂停同步")
                        SyncOutcome.Failed("接口限流")
                    }
                    else -> {
                        settingsRepo.setLastSyncError("同步失败 (HTTP ${e.code()})")
                        SyncOutcome.Failed("同步失败 (HTTP ${e.code()})")
                    }
                }
            } catch (e: Exception) {
                settingsRepo.logDiagnostic("SYNC", "异常: ${e.message ?: e.javaClass.simpleName}")
                settingsRepo.setLastSyncError("网络错误：${e.message ?: "未知"}")
                SyncOutcome.Failed("网络错误：${e.message ?: "未知"}")
            }
        }

    /**
     * Cheap session liveness check used before treating a 401 as a real
     * logout. Network errors count as "alive" so a flaky connection never
     * throws the user back to the login screen.
     */
    private suspend fun sessionProbeAlive(): Boolean = try {
        api.getCurrentUser()
        true
    } catch (e: HttpException) {
        e.code() != 401
    } catch (_: Exception) {
        true
    }

    /** Refreshes a single friend's full profile (used from the detail screen). */
    suspend fun refreshFriend(friendId: String) {
        if (tokenStore.authToken == null) {
            settingsRepo.logDiagnostic("SYNC", "PROFILE: 会话失效，无法刷新好友资料")
            return
        }
        if (!inFlightProfiles.add(friendId)) return
        try {
            profileFetchPermits.withPermit {
                try {
                    fetchAndApplyProfile(friendId)
                } catch (e: HttpException) {
                    if (e.code() == 401) throw e
                    settingsRepo.logDiagnostic("SYNC", "PROFILE: 刷新好友资料失败 HTTP " + e.code())
                } catch (e: Exception) {
                    // Logged instead of swallowed so "刷新没用" is diagnosable.
                    settingsRepo.logDiagnostic("SYNC", "PROFILE: 刷新好友资料失败 " + (e.message ?: e.javaClass.simpleName))
                }
            }
        } finally {
            inFlightProfiles.remove(friendId)
        }
        val refreshed = friendDao.getById(friendId)
        val refreshedBio = refreshed?.bio
        val refreshedNote = refreshed?.note
        val bioState = if (refreshedBio.isNullOrBlank()) "为空" else refreshedBio.length.toString() + " 字"
        val noteState = if (refreshedNote.isNullOrBlank()) "" else "，备注 " + refreshedNote.length.toString() + " 字"
        settingsRepo.logDiagnostic(
            "SYNC",
            "PROFILE: " + (refreshed?.displayName ?: friendId) + " 刷新完成，简介 " + bioState + noteState,
        )
    }

    /**
     * VRChat keeps the bio on the public profile endpoint (/profile/{id}); the
     * user object returned by /users/{id} carries no bio field at all. Every
     * full-profile refresh therefore asks for the profile as well, and a failed
     * lookup simply keeps the cached bio.
     */
    private suspend fun bioSnapshot(user: UserDto): Snapshot {
        val base = Snapshot.fromFull(user)
        val profile = try {
            api.getProfile(user.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            if (e.code() == 401) throw e
            logProfileFailure(user, "HTTP " + e.code())
            null
        } catch (e: Exception) {
            logProfileFailure(user, e.javaClass.simpleName)
            null
        } ?: return base
        profileFailLogged.remove(user.id)
        return base.copy(
            // VRChat answers /profile with an empty bio for some accounts; an
            // empty string there must never wipe the bio /users/{id} returned,
            // otherwise those friends keep showing "（无简介）" forever.
            bio = profile.bio?.trim()?.takeIf { it.isNotEmpty() } ?: base.bio,
            bioLinks = profile.bioLinks?.takeIf { it.isNotEmpty() } ?: base.bioLinks,
            pronouns = profile.pronouns?.takeIf { it.isNotBlank() } ?: base.pronouns,
            // Only this source may also clear a cached bio (an empty bio there
            // means the friend really has none).
            fromProfile = true,
        )
    }

    /** Remembers the last profile failure per friend so a broken 简介 shows up
     *  once in 诊断信息 instead of on every cycle. */
    private val profileFailLogged = ConcurrentHashMap<String, String>()

    private fun logProfileFailure(user: UserDto, reason: String) {
        // Concurrent profile fetches must not corrupt this diagnostic cache.
        val previous = profileFailLogged.put(user.id, reason)
        if (previous == reason) return
        settingsRepo.logDiagnostic("SYNC", "PROFILE: " + user.displayName + " 简介接口失败 " + reason)
    }

    private fun logProfileFailure(friendId: String, displayName: String, reason: String) {
        val previous = profileFailLogged.put(friendId, reason)
        if (previous == reason) return
        settingsRepo.logDiagnostic("SYNC", "PROFILE: " + displayName + " 简介接口失败 " + reason)
    }

    /** Public profile first: it carries the bio, pronouns, trust tags and
     *  avatar in one request. The larger /users object is only a fallback. */
    private suspend fun fetchProfileSnapshot(friend: FriendEntity): Snapshot? {
        try {
            val profile = api.getProfile(friend.id)
            if (!profile.trustTags.isNullOrEmpty() || !profile.tags.isNullOrEmpty() ||
                !profile.userIcon.isNullOrBlank() || !profile.bio.isNullOrBlank()) {
                profileFailLogged.remove(friend.id)
                return Snapshot.fromPublicProfile(profile, friend)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            if (e.code() == 401 || e.code() == 429) throw e
            logProfileFailure(friend.id, friend.displayName, "profile HTTP " + e.code())
        } catch (e: Exception) {
            logProfileFailure(friend.id, friend.displayName, e.javaClass.simpleName)
        }
        // Fallback for accounts/endpoints where /profile is sparse. This path
        // is intentionally slower but preserves the old reliability behaviour.
        val user = api.getUser(friend.id)
        return bioSnapshot(user)
    }

    /** Full-profile fetch for one friend, plus world-name cache fill. */
    private suspend fun fetchAndApplyProfile(friendId: String) {
        val friend = friendDao.getById(friendId) ?: return
        val snapshot = fetchProfileSnapshot(friend) ?: return
        applySnapshot(snapshot, tagsAuthoritative = true)
        val parts = InstanceUtil.parseLocation(snapshot.location ?: friend.location)
        if (parts.worldId != null) {
            val cached = worldDao.getById(parts.worldId)
            if (cached == null) {
                try {
                    val world = api.getWorld(parts.worldId)
                    worldDao.upsert(toWorldEntity(world, System.currentTimeMillis()))
                } catch (_: HttpException) {
                    // world fetch failed; detail screen will show raw id
                }
            }
        }
    }

    /** Keeps reminder-enabled friends fresh on every full sync, so their
     *  online/offline/room changes are detected even after they leave the
     *  friends-online list. */
    private suspend fun refreshWatchedFriends() {
        val watched = friendDao.getWatched()
        if (watched.isEmpty()) return
        for (friend in watched) {
            if (!inFlightProfiles.add(friend.id)) continue
            try {
                profileFetchPermits.withPermit { fetchAndApplyProfile(friend.id) }
            } catch (e: HttpException) {
                if (e.code() == 401) throw e
            } catch (_: Exception) {
                // transient error; retried next cycle
            } finally {
                inFlightProfiles.remove(friend.id)
            }
        }
    }

    private suspend fun performSync(light: Boolean, forceOffline: Boolean): Int {
        val presenceStartedAt = System.currentTimeMillis()
        var changes = 0
        val accountKey = tokenStore.username?.trim()?.lowercase().orEmpty()
            .ifBlank { "default" }
        // The old implementation treated a non-empty Room cache as "already
        // initialised". That skipped the complete online+offline bootstrap for
        // upgrades and for accounts that had cached rows from an older build.
        // Track completion per account instead.
        val initialBootstrap = friendDao.count() == 0 ||
            settingsRepo.lastFullSyncUsername != accountKey
        if (initialBootstrap) {
            // Force one complete profile pass for this account. It is persisted
            // separately from the friend-list flag so an interrupted bootstrap
            // resumes after restart instead of looking complete.
            settingsRepo.setProfileBootstrapDone(false)
        }
        val fullList = forceOffline || initialBootstrap
        if (!light) {
            // Validate the session early so an expired token is detected fast.
            api.getCurrentUser()
        }
        // Online friends stay real-time. Offline friends are refreshed on a
        // manual full sync and once during the first login bootstrap. After
        // that the automatic loop stays lean.
        val online: List<LimitedUserDto>
        val offline: List<LimitedUserDto>?
        if (fullList) {
            // Run both list requests concurrently, but publish each online page
            // as soon as it arrives. The offline list is applied only after the
            // online ids are known, so a broad offline response can never undo
            // a fresh online presence update.
            val fetched = coroutineScope {
                val offlineDeferred = async { fetchAllFriends(offline = true) }
                var onlineChanges = 0
                val onlineList = fetchAllFriends(offline = false) { page ->
                    if (page.isNotEmpty()) {
                        onlineChanges += applySnapshots(
                            page.map { Snapshot.fromLimited(it) },
                            tagsAuthoritative = false,
                        )
                    }
                }
                Triple(onlineList, offlineDeferred.await(), onlineChanges)
            }
            online = fetched.first
            offline = fetched.second
            changes += fetched.third
        } else {
            // Publish each page as soon as it arrives. The final list is still
            // merged below for the offline check, but the UI no longer waits
            // for a second page before showing the first 100 friends.
            online = fetchAllFriends(offline = false) { page ->
                if (page.isNotEmpty()) {
                    changes += applySnapshots(
                        page.map { Snapshot.fromLimited(it) },
                        tagsAuthoritative = false,
                    )
                }
            }
            offline = null
        }
        val onlineIds = online.mapTo(HashSet()) { it.id }
        if (fullList) {
            // Some API responses include online friends in the offline result;
            // never let those rows overwrite the live online snapshot.
            val offlineOnly = offline.orEmpty()
                .asSequence()
                .filter { it.id !in onlineIds }
                .map { Snapshot.fromLimited(it) }
                .toList()
            changes += applySnapshots(offlineOnly, tagsAuthoritative = false)
            // Only mark the complete bootstrap after the offline pages have
            // actually been received and committed. A failed request retries on
            // the next tick rather than leaving a half-initialised cache.
            settingsRepo.setLastFullSyncUsername(accountKey)
            if (initialBootstrap) {
                settingsRepo.logDiagnostic(
                    "SYNC",
                    "首次全量同步: 在线 ${online.size} 位, 离线/全量返回 ${offline.orEmpty().size} 位",
                )
            }
        }
        if (!forceOffline) {
            // Absence from the online list is the offline signal. Updating it
            // locally keeps online/offline accurate at the 5s poll cadence
            // without pulling the (much heavier) offline list every cycle.
            changes += markMissingOffline(onlineIds)
        }
        val profileRows = friendDao.getAll()
        val now = System.currentTimeMillis()
        val shouldStartBootstrap = !settingsRepo.profileBootstrapDone.value &&
            profileRows.isNotEmpty() && !profileBootstrapQueued &&
            now - lastBootstrapAttemptAt >= 5L * 60 * 1000
        if (shouldStartBootstrap) {
            profileBootstrapQueued = true
            lastBootstrapAttemptAt = now
            scheduleDetailWork(
                limit = Int.MAX_VALUE,
                forceAll = true,
                includeNotes = true,
                includeWatched = true,
                reason = "initial",
            )
        } else if (!light) {
            scheduleDetailWork(
                limit = 40,
                forceAll = false,
                includeNotes = true,
                includeWatched = true,
                reason = "manual",
            )
        }
        if (!light) {
            logAvatarStats()
            logInstanceStats()
        } else {
            lightTicks++
            if (lightTicks % PROFILE_BACKFILL_EVERY_TICKS == 0) {
                scheduleBackgroundDetail(
                    limit = PROFILE_BACKFILL_BATCH,
                    reason = "maintenance",
                )
            }
        }
        val presenceElapsed = System.currentTimeMillis() - presenceStartedAt
        if (presenceElapsed > 3_000L) {
            settingsRepo.logDiagnostic(
                "SYNC",
                "presence 用时 ${presenceElapsed}ms（好友 ${online.size} 位）",
            )
        }
        return changes
    }

    private fun scheduleDetailWork(
        limit: Int,
        forceAll: Boolean,
        includeNotes: Boolean,
        includeWatched: Boolean,
        reason: String,
    ) {
        val result = detailRequests.trySend(
            DetailRequest(
                limit = limit.coerceAtLeast(1),
                forceAll = forceAll,
                includeNotes = includeNotes,
                includeWatched = includeWatched,
                reason = reason,
            )
        )
        if (result.isFailure) {
            settingsRepo.logDiagnostic("SYNC", "PROFILE: 详情队列繁忙，稍后重试 ($reason)")
        }
    }

    /** Background ticks are throttled so an initial full scan and the 5s
     *  presence loop cannot build a large queue of duplicate detail jobs. */
    private fun scheduleBackgroundDetail(limit: Int, reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastBackgroundDetailAt < 45_000L) return
        lastBackgroundDetailAt = now
        scheduleDetailWork(
            limit = limit,
            forceAll = false,
            includeNotes = false,
            includeWatched = false,
            reason = reason,
        )
    }

    /** Flips friends we still store as online to offline once they have been
     *  absent from the online list for [MISSING_OFFLINE_STRIKES] cycles. */
    private suspend fun markMissingOffline(onlineIds: Set<String>): Int {
        val offlineSnaps = ArrayList<Snapshot>()
        for (friend in friendDao.getOnline()) {
            if (friend.id in onlineIds) {
                missingOnlineStreak.remove(friend.id)
                continue
            }
            val streak = (missingOnlineStreak[friend.id] ?: 0) + 1
            if (streak < MISSING_OFFLINE_STRIKES) {
                missingOnlineStreak[friend.id] = streak
                continue
            }
            missingOnlineStreak.remove(friend.id)
            offlineSnaps += offlineSnapshot(friend)
        }
        return applySnapshots(offlineSnaps, tagsAuthoritative = false)
    }

    /** Synthetic snapshot meaning "this friend is no longer online"; keeps all
     *  other cached fields (name, avatar, bio) untouched. */
    private fun offlineSnapshot(friend: FriendEntity) = Snapshot(
        id = friend.id,
        displayName = friend.displayName,
        note = null,
        avatarUrl = null,
        avatarFallbackUrl = null,
        bio = null,
        bioLinks = null,
        location = "offline",
        status = null,
        statusDescription = null,
        lastLogin = null,
        lastActivity = null,
        lastPlatform = null,
        tags = null,
        developerType = null,
    )

    /** Pulls the logged-in user's private notes (备注) about their friends and
     *  writes them onto the matching friend rows. A note that disappeared on
     *  VRChat's side clears the local value. Failures (except an expired
     *  session) are logged and ignored so they never stall the main sync. */
    private suspend fun syncUserNotes() {
        try {
            val notes = mutableListOf<UserNoteDto>()
            var offset = 0
            while (true) {
                val page = api.getUserNotes(offset = offset, number = 100)
                notes += page
                if (page.size < 100 || offset >= 900) break
                offset += page.size
            }
            val byTarget = notes
                .mapNotNull { n -> n.targetUserId?.let { id -> id to n.note?.trim()?.takeIf { it.isNotEmpty() } } }
                .toMap()
            var updated = 0
            for (friend in friendDao.getAll()) {
                val newNote = byTarget[friend.id]
                if (friend.note != newNote) {
                    friendDao.updateNote(friend.id, newNote)
                    updated++
                }
            }
            if (byTarget.size != lastNoteCount || updated > 0) {
                lastNoteCount = byTarget.size
                settingsRepo.logDiagnostic("SYNC", "NOTES: " + byTarget.size + " 条备注, 更新 " + updated)
            }
        } catch (e: HttpException) {
            // Notes are optional decoration: even a 401 must never be treated
            // as a session failure (that would kick the user to the login
            // screen on every sync for an endpoint VRChat may not expose).
            val errBody = try { e.response()?.errorBody()?.string()?.take(200) } catch (_: Exception) { null }
            settingsRepo.logDiagnostic("SYNC", "NOTES: HTTP " + e.code() + (errBody?.takeIf { it.isNotBlank() }?.let { " body=" + it } ?: ""))
        } catch (e: Exception) {
            settingsRepo.logDiagnostic("SYNC", "NOTES: " + (e.message ?: e.javaClass.simpleName))
        }
    }
    private var lastNoteCount = -1
    private var lastInstanceStats: String? = null

    /** Logs the access-type distribution of online friends' instance ids once
     *  per change, so unknown instance formats are visible in diagnostics. */
    private suspend fun logInstanceStats() {
        val heads = friendDao.getOnline()
            .mapNotNull { it.instanceId }
            .map { id -> id.substringBefore('~').substringBefore('(').trim().lowercase().ifBlank { "?" } }
            .groupingBy { it }
            .eachCount()
            .toSortedMap()
        val line = "INST: " + heads.entries.joinToString(", ") { "${it.key}x${it.value}" }
        if (line != lastInstanceStats) {
            lastInstanceStats = line
            settingsRepo.logDiagnostic("SYNC", line)
        }
    }

    private var lastAvatarStats: String? = null

    /** Logs how many friends have avatar URLs and which hosts they use, once per change. */
    private suspend fun logAvatarStats() {
        val all = friendDao.getAll()
        val withAvatar = all.count { !it.avatarUrl.isNullOrBlank() }
        val hosts = all.mapNotNull { it.avatarUrl }
            .mapNotNull { u -> runCatching { android.net.Uri.parse(u).host }.getOrNull() }
            .groupingBy { it }.eachCount()
            .entries.sortedByDescending { it.value }.take(4)
            .joinToString(", ") { "${it.key}x${it.value}" }
        val line = "头像: $withAvatar/${all.size} 有地址 [$hosts]"
        if (line != lastAvatarStats) {
            lastAvatarStats = line
            settingsRepo.logDiagnostic("SYNC", line)
        }
    }

    private suspend fun fetchAllFriends(
        offline: Boolean,
        onPage: (suspend (List<LimitedUserDto>) -> Unit)? = null,
    ): List<LimitedUserDto> {
        val all = mutableListOf<LimitedUserDto>()
        var offset = 0
        while (true) {
            val page = api.getFriends(offline = offline, offset = offset, number = 100)
            all += page
            onPage?.invoke(page)
            if (page.size < 100 || offset >= 900) break
            offset += page.size
        }
        return all
    }

    private suspend fun refreshWorlds(limit: Int): Int {
        val online = friendDao.getOnline()
        val worldIds = online.mapNotNull { it.worldId }.distinct()
        if (worldIds.isEmpty()) return 0
        val cached = worldDao.getByIds(worldIds).map { it.id }.toSet()
        val missing = worldIds.filterNot { it in cached }.take(limit)
        if (missing.isEmpty()) return 0
        val now = System.currentTimeMillis()
        val fetched = ConcurrentHashMap<String, WorldEntity>()
        val notFound = ConcurrentHashMap.newKeySet<String>()
        coroutineScope {
            val permits = Semaphore(DETAIL_FETCH_CONCURRENCY)
            missing.map { id ->
                async {
                    permits.withPermit {
                        try {
                            fetched[id] = toWorldEntity(api.getWorld(id), now)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: HttpException) {
                            if (e.code() == 401) throw e
                            if (e.code() == 404) notFound += id
                        } catch (_: Exception) {
                            // transient network error; retried next sync
                        }
                    }
                }
            }.awaitAll()
        }
        val writes = ArrayList<WorldEntity>(missing.size)
        for (id in missing) {
            val world = fetched[id]
            if (world != null) {
                writes += world
            } else if (id in notFound) {
                // Cache a placeholder so we don't refetch a deleted/private
                // world every cycle.
                writes += WorldEntity(
                    id = id, name = "未知世界", thumbnailUrl = null,
                    imageUrl = null, authorName = null, description = null,
                    updatedAt = now,
                )
            }
        }
        if (writes.isNotEmpty()) worldDao.upsertAll(writes)
        return fetched.size
    }

    private val loggedNoAvatarIds: MutableSet<String> = java.util.Collections.synchronizedSet(java.util.HashSet())

    /** Fetches profiles in activity order. A full bootstrap deliberately
     *  includes everyone once; routine work only touches stale/missing rows. */
    private suspend fun refreshProfiles(limit: Int, forceAll: Boolean = false): Int {
        val now = System.currentTimeMillis()
        val targets = friendDao.getAll()
            .asSequence()
            .filter { (forceAll || needsProfileRefresh(it, now)) &&
                (profileRetryAfter[it.id] ?: 0L) <= now }
            .sortedWith(profilePriorityComparator())
            .take(limit.coerceAtMost(5_000))
            .toList()
        if (targets.isEmpty()) return 0
        if (forceAll) {
            settingsRepo.logDiagnostic("SYNC", "PROFILE: 初始化队列 ${targets.size} 位好友")
        }

        val fetchedById = ConcurrentHashMap<String, Snapshot>()
        val goneIds = ConcurrentHashMap.newKeySet<String>()
        coroutineScope {
            targets.map { friend ->
                async {
                    if (!inFlightProfiles.add(friend.id)) return@async
                    try {
                        profileFetchPermits.withPermit {
                            try {
                                fetchProfileSnapshot(friend)?.let { fetchedById[friend.id] = it }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: HttpException) {
                                if (e.code() == 401 || e.code() == 429) throw e
                                if (e.code() == 404) goneIds += friend.id
                                profileRetryAfter[friend.id] = now + 5L * 60 * 1000
                            } catch (_: Exception) {
                                // Transient error; retried by the next detail pass.
                                profileRetryAfter[friend.id] = now + 2L * 60 * 1000
                            }
                        }
                    } finally {
                        inFlightProfiles.remove(friend.id)
                    }
                }
            }.awaitAll()
        }

        // Fetching is parallel, but all rows are committed by one transaction:
        // history stays ordered and concurrent profile responses cannot race
        // each other on the same friend row.
        val snapshots = targets.mapNotNull { fetchedById[it.id] }
        for (snapshot in snapshots) profileRetryAfter.remove(snapshot.id)
        val changes = applySnapshots(snapshots, tagsAuthoritative = true)

        val fetched = snapshots.size
        val withAvatar = snapshots.count { !it.avatarUrl.isNullOrBlank() }
        val missingAvatar = targets.count { it.avatarUrl.isNullOrBlank() }
        for (friend in targets) {
            val snap = fetchedById[friend.id] ?: continue
            if (friend.avatarUrl.isNullOrBlank() && snap.avatarUrl.isNullOrBlank()) {
                // The full profile really has no usable avatar URL; report it
                // once per friend so the cause is visible in diagnostics.
                if (loggedNoAvatarIds.add(friend.id)) {
                    settingsRepo.logDiagnostic("SYNC", "PROFILE: " + friend.displayName + " has no avatar URL in full profile")
                }
            }
        }
        for (id in goneIds) {
            // Friend no longer exists; remove locally.
            friendDao.deleteById(id)
            historyDao.deleteForFriend(id)
        }
        if (fetched > 0 && missingAvatar > 0) {
            settingsRepo.logDiagnostic(
                "SYNC", "AVATAR backfill: fetched " + fetched + " profiles (" + withAvatar + " have avatar URL, " + missingAvatar + " were missing)"
            )
        }
        return changes
    }

    private fun needsProfileRefresh(friend: FriendEntity, now: Long): Boolean {
        val activeAge = if (friend.lastActiveAt > 0L) now - friend.lastActiveAt else Long.MAX_VALUE
        if (friend.avatarUrl.isNullOrBlank()) {
            // Retry missing avatars while the friend is recent, but do not let
            // a permanently unavailable image starve the queue forever.
            if (!friend.isOnline && activeAge > 30L * 24 * 60 * 60 * 1000 &&
                friend.profileCheckedAt > 0L && friend.tagsCheckedAt > 0L) return false
            return true
        }
        if (friend.profileCheckedAt <= 0L || friend.tagsCheckedAt <= 0L) return true

        // Once the first full bootstrap has run, dormant offline friends no
        // longer consume automatic profile calls.
        if (!friend.isOnline && activeAge > 30L * 24 * 60 * 60 * 1000) return false

        val tagTtl = if (friend.isOnline) 24L * 60 * 60 * 1000 else 72L * 60 * 60 * 1000
        if (now - friend.tagsCheckedAt > tagTtl) return true

        val profileTtl = if (friend.isOnline) 2L * 60 * 60 * 1000 else 24L * 60 * 60 * 1000
        if (now - friend.profileCheckedAt > profileTtl) return true

        if (friend.bio.isNullOrBlank()) {
            val blankBioTtl = if (friend.isOnline) 30L * 60 * 1000 else 24L * 60 * 60 * 1000
            if (now - friend.profileCheckedAt > blankBioTtl) return true
        }
        return false
    }

    private fun profilePriorityComparator(): Comparator<FriendEntity> =
        compareByDescending<FriendEntity> { it.isOnline }
            .thenByDescending { it.notify }
            .thenByDescending { it.pinned }
            .thenByDescending { it.lastActiveAt }
            .thenBy { it.tagsCheckedAt }

    /** Builds a friend row and records any history events without writing it.
     *  Keeping the write separate lets a whole friends page be committed in
     *  one transaction. */
    private suspend fun prepareSnapshot(
        snap: Snapshot,
        tagsAuthoritative: Boolean,
        old: FriendEntity?,
    ): PreparedSnapshot {
        val now = System.currentTimeMillis()
        val parts = InstanceUtil.parseLocation(snap.location)
        // Location is authoritative: "private"/"traveling"/"local" must CLEAR
        // the cached world id instead of keeping the stale one, otherwise every
        // poll looks like another room change and repeats the same notification.
        val detailsOnly = snap.detailsOnly
        val hasLocation = !detailsOnly && snap.location != null
        val isOnline = if (detailsOnly) {
            old?.isOnline ?: false
        } else {
            snap.isOnlineOverride
                ?: if (hasLocation) parts.isOnline else old?.isOnline ?: false
        }
        val newWorldId = if (hasLocation) parts.worldId else old?.worldId
        val newInstanceId = if (hasLocation) parts.instanceId else old?.instanceId
        val parsedActiveAt = TimeUtil.parseIsoToEpoch(snap.lastActivity)
            ?: TimeUtil.parseIsoToEpoch(snap.lastLogin)
        // Do not rewrite this value on every 5s tick: an online friend is
        // already top-priority, and changing a hidden timestamp would make
        // Room re-emit rows and could reintroduce list jank.
        val newLastActiveAt = if (detailsOnly) {
            old?.lastActiveAt ?: 0L
        } else when {
            isOnline -> if (old?.isOnline == true) old.lastActiveAt else now
            parsedActiveAt != null -> parsedActiveAt
            else -> old?.lastActiveAt ?: 0L
        }

        // Tags are only meaningful when they come from a full profile.
        val newTags = if (tagsAuthoritative && !snap.tags.isNullOrEmpty()) snap.tags else null
        val rank = if (newTags != null) TrustRank.fromTags(newTags) else old?.trustRank?.let(::rankFromName) ?: TrustRank.VISITOR
        val tagsWereKnownBefore = old != null && old.tagsCheckedAt > 0L

        val entity = FriendEntity(
            id = snap.id,
            displayName = snap.displayName.ifBlank { old?.displayName ?: snap.id },
            note = snap.note?.takeIf { it.isNotBlank() } ?: old?.note,
            avatarUrl = snap.avatarUrl ?: old?.avatarUrl,
            avatarFallbackUrl = snap.avatarFallbackUrl ?: old?.avatarFallbackUrl,
            // The lightweight friends list cannot see the real bio; a blank
            // value from it must never wipe the text fetched from the profile.
            bio = if (snap.fromProfile) snap.bio
            else snap.bio?.takeIf { it.isNotBlank() } ?: old?.bio,
            bioLinksJson = snap.bioLinks?.takeIf { it.isNotEmpty() }?.let(::encodeList) ?: old?.bioLinksJson,
            pronouns = snap.pronouns?.takeIf { it.isNotBlank() } ?: old?.pronouns,
            tagsJson = newTags?.let(::encodeList) ?: old?.tagsJson,
            trustRank = rank.name,
            isTroll = if (newTags != null) TrustRank.isTroll(newTags) else old?.isTroll ?: false,
            isModerator = if (newTags != null) TrustRank.isModerator(newTags, snap.developerType)
            else old?.isModerator ?: TrustRank.isModerator(null, snap.developerType),
            status = if (detailsOnly) old?.status else snap.status ?: old?.status,
            statusDescription = if (detailsOnly) old?.statusDescription
            else snap.statusDescription ?: old?.statusDescription,
            location = if (detailsOnly) old?.location else snap.location ?: old?.location,
            worldId = newWorldId,
            instanceId = newInstanceId,
            isOnline = isOnline,
            lastLogin = if (detailsOnly) old?.lastLogin else snap.lastLogin ?: old?.lastLogin,
            lastActivity = if (detailsOnly) old?.lastActivity else snap.lastActivity ?: old?.lastActivity,
            lastPlatform = if (detailsOnly) old?.lastPlatform else snap.lastPlatform ?: old?.lastPlatform,
            lastActiveAt = newLastActiveAt,
            tagsCheckedAt = if (tagsAuthoritative) now else old?.tagsCheckedAt ?: 0L,
            profileCheckedAt = if (snap.fromProfile) now else old?.profileCheckedAt ?: 0L,
            lastSeenAt = now,
            updatedAt = now,
            // Pin state is user preference; never reset it during sync.
            pinned = old?.pinned ?: false,
            // Per-friend reminder flag is also a user preference; keep it.
            notify = old?.notify ?: false,
        )

        // Light polls must not rewrite rows that did not change; that would
        // re-emit the whole friend list every cycle and churn the UI while scrolling.
        if (!tagsAuthoritative && old != null && entity.sameVisibleAs(old) &&
            entity.lastActiveAt == old.lastActiveAt) {
            return PreparedSnapshot(entity = null, changes = 0)
        }

        var changes = 0
        if (old != null) {
            val snapBio = snap.bio
            if (snapBio != null && old.bio != snapBio) {
                if (recordEvent(snap.id, HistoryType.BIO, old.bio, snapBio, now)) changes++
            }
            // Only record rank changes once real tags have been observed before
            // (avoids a fake "Visitor -> X" event on the first tag fetch).
            if (newTags != null && tagsWereKnownBefore && old.trustRank != rank.name) {
                if (recordEvent(snap.id, HistoryType.RANK, old.trustRank, rank.name, now)) changes++
            }
            if (old.isOnline != isOnline) {
                if (recordEvent(snap.id, HistoryType.STATUS, old.isOnline.toStatusZh(), isOnline.toStatusZh(), now)) changes++
            }
            if (old.isOnline && isOnline && old.worldId != newWorldId) {
                if (recordEvent(snap.id, HistoryType.ROOM, old.worldId, newWorldId, now)) changes++
            }
        }
        return PreparedSnapshot(entity = entity, changes = changes)
    }

    private suspend fun applySnapshot(snap: Snapshot, tagsAuthoritative: Boolean): Int {
        val prepared = prepareSnapshot(
            snap = snap,
            tagsAuthoritative = tagsAuthoritative,
            old = friendDao.getById(snap.id),
        )
        prepared.entity?.let { friendDao.upsert(it) }
        return prepared.changes
    }

    /** Applies a complete friends page with one database read and one batched
     *  write. The previous per-friend upsert produced 100+ Room invalidations
     *  during the first sync, so the UI re-sorted and redrew the list dozens of
     *  times before it finally appeared. */
    private suspend fun applySnapshots(
        snaps: List<Snapshot>,
        tagsAuthoritative: Boolean,
    ): Int {
        // Most 5s ticks have no offline transitions; never open a transaction
        // just to write nothing.
        if (snaps.isEmpty()) return 0
        return database.withTransaction {
            val oldById = friendDao.getAll().associateBy { it.id }
            var changes = 0
            val writes = ArrayList<FriendEntity>(snaps.size)
            for (snap in snaps) {
                val prepared = prepareSnapshot(snap, tagsAuthoritative, oldById[snap.id])
                prepared.entity?.let { writes += it }
                changes += prepared.changes
            }
            if (writes.isNotEmpty()) friendDao.upsertAll(writes)
            changes
        }
    }

    private data class PreparedSnapshot(
        val entity: FriendEntity?,
        val changes: Int,
    )

    /** Inserts a history event unless the same transition (either direction)
     *  for the same friend was recorded within the flap window. */
    private suspend fun recordEvent(
        friendId: String,
        type: String,
        oldValue: String?,
        newValue: String?,
        now: Long,
    ): Boolean {
        // Never store the same transition twice in a row: if the latest event
        // for this friend/type has identical values it is the same change being
        // re-detected (e.g. a stale comparison), not a new one.
        val latest = historyDao.getLatestFor(friendId, type)
        if (latest != null && latest.oldValue == oldValue && latest.newValue == newValue) return false
        val key = friendId + "|" + type + "|" +
            listOf(oldValue.orEmpty(), newValue.orEmpty()).sorted().joinToString("|")
        // ConcurrentHashMap.put returns the previous value atomically, so two
        // simultaneous presence/detail writes cannot both pass this guard.
        val last = flapCooldowns.put(key, now) ?: 0L
        if (now - last < EVENT_FLAP_MS) return false
        historyDao.insert(
            HistoryEventEntity(
                friendId = friendId, type = type,
                oldValue = oldValue, newValue = newValue, timestamp = now
            )
        )
        return true
    }

    private fun toWorldEntity(dto: com.vrc.friendtracker.data.api.dto.WorldDto, now: Long) = WorldEntity(
        id = dto.id,
        name = dto.name.ifBlank { dto.id },
        thumbnailUrl = dto.thumbnailImageUrl ?: dto.imageUrl,
        imageUrl = dto.imageUrl,
        authorName = dto.authorName,
        description = dto.description,
        updatedAt = now,
        capacity = dto.capacity,
        releaseStatus = dto.releaseStatus,
        tags = dto.tags?.takeIf { it.isNotEmpty() }?.let(::encodeList),
    )

    private fun encodeList(items: List<String>): String =
        items.joinToString("\u0001")

    private fun FriendEntity.sameVisibleAs(other: FriendEntity): Boolean =
        id == other.id &&
        displayName == other.displayName &&
        note == other.note &&
        avatarUrl == other.avatarUrl &&
        avatarFallbackUrl == other.avatarFallbackUrl &&
        bio == other.bio &&
        bioLinksJson == other.bioLinksJson &&
        pronouns == other.pronouns &&
        tagsJson == other.tagsJson &&
        trustRank == other.trustRank &&
        isTroll == other.isTroll &&
        isModerator == other.isModerator &&
        status == other.status &&
        statusDescription == other.statusDescription &&
        location == other.location &&
        worldId == other.worldId &&
        instanceId == other.instanceId &&
        isOnline == other.isOnline &&
        lastLogin == other.lastLogin &&
        lastActivity == other.lastActivity &&
        lastPlatform == other.lastPlatform

    private fun rankFromName(name: String): TrustRank =
        runCatching { TrustRank.valueOf(name) }.getOrDefault(TrustRank.VISITOR)

    private fun Boolean.toStatusZh(): String = if (this) "在线" else "离线"

    /** Normalized view of either the friends-list DTO or the full-profile DTO. */
    private data class Snapshot(
        val id: String,
        val displayName: String,
        val note: String?,
        val avatarUrl: String?,
        val avatarFallbackUrl: String?,
        val bio: String?,
        val bioLinks: List<String>?,
        val location: String?,
        val status: String?,
        val statusDescription: String?,
        val lastLogin: String?,
        val lastActivity: String?,
        val lastPlatform: String?,
        val tags: List<String>?,
        val developerType: String?,
        val pronouns: String? = null,
        /** True when this snapshot came from a public-profile fetch, the only
         *  source that can also clear a cached bio. */
        val fromProfile: Boolean = false,
        /** Set by pipeline events that only carry a user id and event type. */
        val isOnlineOverride: Boolean? = null,
        /** Profile refreshes may change bio/tags/avatar, but must never write
         *  presence fields: a slow profile response could otherwise overwrite
         *  a room change that arrived from the 5s poll in the meantime. */
        val detailsOnly: Boolean = false,
    ) {
        companion object {
            fun fromLimited(dto: LimitedUserDto) = Snapshot(
                id = dto.id,
                displayName = dto.displayName,
                note = dto.note?.takeIf { it.isNotBlank() },
                // VRC+ profile picture (profilePicOverride) is the primary
                // avatar; keep the model avatar (currentAvatar*) as fallback
                // for when the VRC+ picture cannot be loaded.
                avatarUrl = dto.profilePicOverrideThumbnail?.takeIf { it.isNotBlank() }
                    ?: dto.profilePicOverride?.takeIf { it.isNotBlank() }
                    ?: dto.currentAvatarThumbnailImageUrl?.takeIf { it.isNotBlank() }
                    ?: dto.currentAvatarImageUrl?.takeIf { it.isNotBlank() },
                avatarFallbackUrl = if (!dto.profilePicOverrideThumbnail.isNullOrBlank() || !dto.profilePicOverride.isNullOrBlank())
                    dto.currentAvatarThumbnailImageUrl?.takeIf { it.isNotBlank() }
                        ?: dto.currentAvatarImageUrl?.takeIf { it.isNotBlank() }
                else null,
                bio = dto.bio,
                bioLinks = dto.bioLinks,
                location = dto.location,
                status = dto.status,
                statusDescription = dto.statusDescription,
                lastLogin = dto.lastLogin,
                lastActivity = dto.lastActivity,
                lastPlatform = dto.lastPlatform,
                tags = dto.tags,
                developerType = dto.developerType,
                pronouns = dto.pronouns,
            )

            fun fromFull(dto: UserDto) = Snapshot(
                id = dto.id,
                displayName = dto.displayName,
                note = dto.note?.takeIf { it.isNotBlank() },
                // VRC+ profile picture (profilePicOverride) is the primary
                // avatar; keep the model avatar (currentAvatar*) as fallback
                // for when the VRC+ picture cannot be loaded.
                avatarUrl = dto.profilePicOverrideThumbnail?.takeIf { it.isNotBlank() }
                    ?: dto.profilePicOverride?.takeIf { it.isNotBlank() }
                    ?: dto.currentAvatarThumbnailImageUrl?.takeIf { it.isNotBlank() }
                    ?: dto.currentAvatarImageUrl?.takeIf { it.isNotBlank() },
                avatarFallbackUrl = if (!dto.profilePicOverrideThumbnail.isNullOrBlank() || !dto.profilePicOverride.isNullOrBlank())
                    dto.currentAvatarThumbnailImageUrl?.takeIf { it.isNotBlank() }
                        ?: dto.currentAvatarImageUrl?.takeIf { it.isNotBlank() }
                else null,
                bio = dto.bio,
                bioLinks = dto.bioLinks,
                location = null,
                status = null,
                statusDescription = null,
                lastLogin = null,
                lastActivity = null,
                lastPlatform = null,
                tags = dto.tags,
                developerType = dto.developerType,
                pronouns = dto.pronouns,
                detailsOnly = true,
            )

            fun fromPublicProfile(dto: PublicProfileDto, existing: FriendEntity): Snapshot {
                val primary = dto.profilePicOverride?.takeIf { it.isNotBlank() }
                    ?: dto.userIcon?.takeIf { it.isNotBlank() }
                    ?: dto.currentAvatarThumbnailImageUrl?.takeIf { it.isNotBlank() }
                    ?: dto.currentAvatarImageUrl?.takeIf { it.isNotBlank() }
                val fallback = if (!dto.profilePicOverride.isNullOrBlank() || !dto.userIcon.isNullOrBlank()) {
                    dto.currentAvatarThumbnailImageUrl?.takeIf { it.isNotBlank() }
                        ?: dto.currentAvatarImageUrl?.takeIf { it.isNotBlank() }
                } else null
                return Snapshot(
                    id = dto.id.ifBlank { existing.id },
                    displayName = dto.displayName.ifBlank { existing.displayName },
                    note = null,
                    avatarUrl = primary,
                    avatarFallbackUrl = fallback,
                    bio = dto.bio,
                    bioLinks = dto.bioLinks,
                    location = null,
                    status = null,
                    statusDescription = null,
                    lastLogin = null,
                    lastActivity = null,
                    lastPlatform = null,
                    tags = dto.trustTags?.takeIf { it.isNotEmpty() } ?: dto.tags,
                    developerType = null,
                    pronouns = dto.pronouns,
                    fromProfile = true,
                    detailsOnly = true,
                )
            }

            fun fromExisting(existing: FriendEntity) = Snapshot(
                id = existing.id,
                displayName = existing.displayName,
                note = null,
                avatarUrl = null,
                avatarFallbackUrl = null,
                bio = null,
                bioLinks = null,
                location = null,
                status = null,
                statusDescription = null,
                lastLogin = null,
                lastActivity = null,
                lastPlatform = null,
                tags = null,
                developerType = null,
            )
        }
    }
}
