package ua.co.tensa.modules.discord;

import ua.co.tensa.Message;

import java.io.IOException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

final class DiscordLinkService implements AutoCloseable {
    enum ResultType {
        LINKED,
        INVALID_CODE,
        EXPIRED_CODE,
        PLAYER_ALREADY_LINKED,
        DISCORD_ALREADY_LINKED,
        ROLE_FAILED,
        UNLINKED,
        NOT_LINKED,
        BUSY,
        FAILED
    }

    record Result(ResultType type, LinkedAccount account) {
        static Result of(ResultType type) {
            return new Result(type, null);
        }
    }

    record IssuedCode(String code, Instant expiresAt, LinkedAccount existingAccount) {
        boolean issued() {
            return code != null;
        }
    }

    private final DiscordLinkRepository store;
    private final LinkCodeRegistry codes;
    private final DiscordGateway gateway;
    private final DiscordSettings settings;
    private final ThreadPoolExecutor executor;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final java.util.Set<CompletableFuture<?>> pendingRequests =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final AtomicReference<CompletableFuture<Void>> roleReconciliation = new AtomicReference<>();
    private final java.util.concurrent.ConcurrentHashMap<UUID, CompletableFuture<Void>> playerRoleChecks =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<DiscordGateway.NicknameSyncResult> loggedNicknameFailures =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    DiscordLinkService(DiscordLinkRepository store, LinkCodeRegistry codes, DiscordGateway gateway, DiscordSettings settings) {
        this.store = store;
        this.codes = codes;
        this.gateway = gateway;
        this.settings = settings;
        this.executor = new ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(settings.linkExecutorCapacity()),
                runnable -> Thread.ofPlatform().name("tensa-discord-linking").daemon(true).unstarted(runnable),
                new ThreadPoolExecutor.AbortPolicy()
        );
    }

    IssuedCode issue(UUID playerUuid, String playerName, Instant now) {
        Optional<LinkedAccount> existing = store.findByPlayer(playerUuid);
        if (existing.isPresent()) {
            return new IssuedCode(null, null, existing.get());
        }
        String code = codes.issue(playerUuid, playerName, now);
        return new IssuedCode(code, now.plus(settings.linkCodeTtl()), null);
    }

    CompletableFuture<Optional<LinkedAccount>> status(UUID playerUuid) {
        return submit(() -> store.findByPlayer(playerUuid));
    }

    CompletableFuture<Result> complete(String code, String discordUserId, String discordUserName) {
        return submit(() -> completeBlocking(code, discordUserId, discordUserName));
    }

    CompletableFuture<Result> unlink(UUID playerUuid) {
        return submit(() -> unlinkBlocking(playerUuid));
    }

    // shortcut: matches the name saved at link time, so a renamed player is found by the old name; match online UUIDs if that bites.
    Optional<LinkedAccount> findByPlayerName(String playerName) {
        return store.all().stream()
                .filter(account -> account.playerName().equalsIgnoreCase(playerName))
                .findFirst();
    }

    boolean isPlayerLinked(UUID playerUuid) {
        return playerUuid != null && store.findByPlayer(playerUuid).isPresent();
    }

    boolean isDiscordLinked(String discordUserId) {
        return discordUserId != null && store.findByDiscord(discordUserId).isPresent();
    }

    int codeCount() {
        return codes.size();
    }

    int linkCount() {
        return store.size();
    }

    int cleanupExpiredCodes(Instant now) {
        return codes.purgeExpired(now);
    }

    void reconcileRoles() {
        if (closed.get() || roleReconciliation.get() != null) {
            return;
        }
        CompletableFuture<Void> promise = new CompletableFuture<>();
        if (!roleReconciliation.compareAndSet(null, promise)) {
            return;
        }
        try {
            executor.execute(() -> startRoleReconciliation(promise));
        } catch (RejectedExecutionException rejected) {
            roleReconciliation.compareAndSet(promise, null);
            promise.completeExceptionally(rejected);
        }
    }

    void reconcileRole(UUID playerUuid) {
        if (playerUuid == null || closed.get()) {
            return;
        }
        CompletableFuture<Void> marker = new CompletableFuture<>();
        if (playerRoleChecks.putIfAbsent(playerUuid, marker) != null) {
            return;
        }
        CompletableFuture<Void> check = submit(() -> {
            Optional<LinkedAccount> account = store.findByPlayer(playerUuid);
            if (account.isPresent()) {
                LinkedAccount linked = account.orElseThrow();
                if (!settings.linkedRoleId().isBlank()) {
                    awaitGatewayReadyForRole();
                    await(gateway.assignLinkedRole(linked.discordUserId()));
                }
                syncNickname(linked);
            }
            return null;
        });
        check.whenComplete((ignored, error) -> {
            if (error == null) {
                marker.complete(null);
            } else {
                marker.completeExceptionally(error);
            }
            playerRoleChecks.remove(playerUuid, marker);
        });
    }

    int queueDepth() {
        return executor.getQueue().size();
    }

    private void startRoleReconciliation(CompletableFuture<Void> promise) {
        AtomicInteger failures = new AtomicInteger();
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (LinkedAccount account : store.all()) {
            chain = chain.thenCompose(ignored -> {
                if (closed.get()) return CompletableFuture.completedFuture(null);
                // Serialize side effects with link/unlink and revalidate the startup
                // snapshot when this account reaches the bounded worker queue.
                return submit(() -> {
                    if (closed.get() || !store.findByPlayer(account.playerUuid()).filter(account::equals).isPresent()) {
                        return null;
                    }
                    try {
                        assignConfiguredRole(account.discordUserId());
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw interrupted;
                    } catch (Exception error) {
                        failures.incrementAndGet();
                    }
                    syncNickname(account);
                    return null;
                });
            });
        }
        chain.whenComplete((ignored, error) -> {
            if (error == null) {
                promise.complete(null);
            } else {
                promise.completeExceptionally(error);
            }
            roleReconciliation.compareAndSet(promise, null);
            if (failures.get() > 0) {
                Message.warn("Discord linked-role reconciliation failed for " + failures.get() + " account(s)");
            }
        });
    }

    private Result completeBlocking(String code, String discordUserId, String discordUserName) {
        LinkCodeRegistry.ConsumeResult consumed = codes.consume(code, Instant.now());
        if (consumed.status() == LinkCodeRegistry.ConsumeStatus.INVALID) {
            return Result.of(ResultType.INVALID_CODE);
        }
        if (consumed.status() == LinkCodeRegistry.ConsumeStatus.EXPIRED) {
            return Result.of(ResultType.EXPIRED_CODE);
        }

        LinkCodeRegistry.PendingLink pending = consumed.pendingLink();
        LinkedAccount account = new LinkedAccount(
                pending.playerUuid(),
                pending.playerName(),
                discordUserId,
                DiscordSanitizer.truncate(DiscordSanitizer.normalize(discordUserName), 80),
                Instant.now()
        );
        try {
            DiscordLinkRepository.LinkOutcome outcome = store.link(account);
            if (outcome == DiscordLinkRepository.LinkOutcome.ALREADY_LINKED
                    || outcome == DiscordLinkRepository.LinkOutcome.PLAYER_LINKED_ELSEWHERE) {
                return Result.of(ResultType.PLAYER_ALREADY_LINKED);
            }
            if (outcome == DiscordLinkRepository.LinkOutcome.DISCORD_LINKED_ELSEWHERE) {
                return Result.of(ResultType.DISCORD_ALREADY_LINKED);
            }
            try {
                assignConfiguredRole(discordUserId);
            } catch (Exception roleFailure) {
                Message.warn("Discord link role assignment failed failure=" + safeFailureClass(roleFailure));
                store.unlink(account.playerUuid());
                return Result.of(ResultType.ROLE_FAILED);
            }
            scheduleNicknameSync(account);
            return new Result(ResultType.LINKED, account);
        } catch (IOException e) {
            return Result.of(ResultType.FAILED);
        }
    }

    private void scheduleNicknameSync(LinkedAccount account) {
        try {
            executor.execute(() -> syncNickname(account));
        } catch (RejectedExecutionException rejected) {
            Message.warn("Discord nickname sync dropped result=BUSY");
        }
    }

    private void syncNickname(LinkedAccount account) {
        try {
            DiscordGateway.NicknameSyncResult result = gateway
                    .syncNickname(account.discordUserId(), account.playerName())
                    .get(settings.deliveryTimeout().toMillis(), TimeUnit.MILLISECONDS);
            logNicknameResult(result);
        } catch (Exception error) {
            Message.warn("Discord nickname sync failed result=FAILED failure=" + safeFailureClass(error));
        }
    }

    private void logNicknameResult(DiscordGateway.NicknameSyncResult result) {
        if (result != null && !result.succeeded() && loggedNicknameFailures.add(result)) {
            Message.warn("Discord nickname sync failed result=" + result.name());
        }
    }

    private static String safeFailureClass(Throwable error) {
        Throwable current = error;
        while ((current instanceof java.util.concurrent.CompletionException
                || current instanceof java.util.concurrent.ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current == null ? "Unknown" : current.getClass().getSimpleName();
    }

    private Result unlinkBlocking(UUID playerUuid) {
        Optional<LinkedAccount> existing = store.findByPlayer(playerUuid);
        if (existing.isEmpty()) {
            return Result.of(ResultType.NOT_LINKED);
        }
        LinkedAccount account = existing.get();
        try {
            removeConfiguredRole(account.discordUserId());
        } catch (Exception e) {
            return Result.of(ResultType.ROLE_FAILED);
        }
        try {
            store.unlink(playerUuid);
            codes.invalidate(playerUuid);
            return new Result(ResultType.UNLINKED, account);
        } catch (IOException e) {
            try {
                assignConfiguredRole(account.discordUserId());
            } catch (Exception ignored) {
                Message.warn("Discord role compensation failed after a local unlink storage error");
            }
            return Result.of(ResultType.FAILED);
        }
    }

    private void await(CompletableFuture<Void> future) throws Exception {
        future.get(settings.deliveryTimeout().toMillis(), TimeUnit.MILLISECONDS);
    }

    private void assignConfiguredRole(String discordUserId) throws Exception {
        if (settings.linkedRoleId().isBlank()) {
            return;
        }
        awaitGatewayReadyForRole();
        await(gateway.assignLinkedRole(discordUserId));
    }

    private void removeConfiguredRole(String discordUserId) throws Exception {
        if (settings.linkedRoleId().isBlank()) {
            return;
        }
        awaitGatewayReadyForRole();
        await(gateway.removeLinkedRole(discordUserId));
    }

    private void awaitGatewayReadyForRole() throws InterruptedException {
        if (settings.linkedRoleId().isBlank()) {
            return;
        }
        long deadline = System.nanoTime() + settings.deliveryTimeout().toNanos();
        while (!closed.get() && !gateway.isReady() && System.nanoTime() < deadline) {
            Thread.sleep(100L);
        }
        if (!gateway.isReady()) {
            throw new IllegalStateException("Discord gateway is unavailable for a role operation");
        }
    }

    private <T> CompletableFuture<T> submit(ThrowingSupplier<T> task) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Discord linking service is closed"));
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        pendingRequests.add(future);
        future.whenComplete((ignored, error) -> pendingRequests.remove(future));
        try {
            executor.execute(() -> {
                if (future.isDone()) {
                    return;
                }
                try {
                    future.complete(task.get());
                } catch (Throwable e) {
                    future.completeExceptionally(e);
                }
            });
        } catch (RejectedExecutionException e) {
            future.completeExceptionally(e);
        }
        return future;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        CompletableFuture<Void> reconciliation = roleReconciliation.getAndSet(null);
        if (reconciliation != null) {
            reconciliation.cancel(false);
        }
        playerRoleChecks.values().forEach(future -> future.cancel(false));
        playerRoleChecks.clear();
        executor.shutdown();
        try {
            if (!executor.awaitTermination(3, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        } finally {
            // shutdownNow drops queued Runnables; their callers must not retain
            // futures that can never complete after this runtime is retired.
            pendingRequests.forEach(future -> future.cancel(false));
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T> {
        T get() throws Exception;
    }
}
