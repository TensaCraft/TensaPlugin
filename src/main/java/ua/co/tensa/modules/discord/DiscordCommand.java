package ua.co.tensa.modules.discord;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.proxy.Player;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class DiscordCommand implements SimpleCommand {
    static final String ADMIN_PERMISSION = "tensa.discord.admin";

    private final DiscordRuntime runtime;

    DiscordCommand(DiscordRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public void execute(Invocation invocation) {
        String[] args = invocation.arguments();
        if (args.length > 1 && args[0].equalsIgnoreCase("unlink")) {
            adminUnlink(invocation.source(), args[1]);
            return;
        }
        if (!(invocation.source() instanceof Player player)) {
            DiscordMessages.send(
                    invocation.source(),
                    "discord_player_only",
                    "<red>Ця команда доступна лише гравцям.</red>",
                    Map.of()
            );
            return;
        }

        String action = invocation.arguments().length == 0
                ? ""
                : invocation.arguments()[0].toLowerCase(Locale.ROOT);
        switch (action) {
            case "link" -> link(player);
            case "unlink" -> unlink(player, player.getUniqueId(), null);
            case "status" -> status(player);
            default -> usage(player);
        }
    }

    @Override
    public CompletableFuture<List<String>> suggestAsync(Invocation invocation) {
        if (invocation.arguments().length > 1) {
            return CompletableFuture.completedFuture(List.of());
        }
        String prefix = invocation.arguments().length == 0
                ? ""
                : invocation.arguments()[0].toLowerCase(Locale.ROOT);
        return CompletableFuture.completedFuture(List.of("link", "unlink", "status").stream()
                .filter(value -> value.startsWith(prefix))
                .toList());
    }

    private void link(Player player) {
        DiscordLinkService.IssuedCode issued = runtime.issueLinkCode(
                player.getUniqueId(),
                player.getUsername()
        );
        if (!issued.issued()) {
            DiscordMessages.send(
                    player,
                    "discord_link_already",
                    "<yellow>Ваш Minecraft-акаунт уже прив'язаний до Discord.</yellow>",
                    Map.of()
            );
            return;
        }
        long minutes = Math.max(1L, (Duration.between(java.time.Instant.now(), issued.expiresAt()).toSeconds() + 59L) / 60L);
        DiscordMessages.send(
                player,
                "discord_link_code",
                "<green>Код прив'язки:</green> <white>{code}</white> "
                        + "<click:copy_to_clipboard:'{code}'><hover:show_text:'<gray>Натисніть, щоб скопіювати</gray>'>"
                        + "<aqua>[Скопіювати]</aqua></hover></click>"
                        + "<gray>. У Discord виконайте </gray><white>/{command} code:{code}</white>"
                        + "<gray>. Код діє {minutes} хв.</gray>",
                Map.of(
                        "code", issued.code(),
                        "command", runtime.linkCommandName(),
                        "minutes", Long.toString(minutes)
                )
        );
    }

    private void status(Player player) {
        runtime.linkStatus(player.getUniqueId()).whenComplete((account, error) -> {
            if (error != null) {
                sendBusy(player);
                return;
            }
            if (account.isEmpty()) {
                DiscordMessages.send(
                        player,
                        "discord_status_unlinked",
                        "<gray>Discord-акаунт не прив'язано.</gray>",
                        Map.of()
                );
                return;
            }
            runtime.reconcileLinkedRole(player.getUniqueId());
            DiscordMessages.send(
                    player,
                    "discord_status_linked",
                    "<green>Прив'язано до Discord:</green> <white>{discord}</white>",
                    Map.of("discord", DiscordSanitizer.forMinecraft(account.get().discordUserName(), 80))
            );
        });
    }

    private void adminUnlink(CommandSource source, String playerName) {
        if (!source.hasPermission(ADMIN_PERMISSION)) {
            DiscordMessages.send(
                    source,
                    "discord_admin_no_permission",
                    "<red>Недостатньо прав, щоб відв'язати іншого гравця.</red>",
                    Map.of()
            );
            return;
        }
        Optional<LinkedAccount> account = runtime.findLinkedPlayer(playerName);
        if (account.isEmpty()) {
            sendTargetNotLinked(source, playerName);
            return;
        }
        unlink(source, account.get().playerUuid(), account.get().playerName());
    }

    /** targetName is null when players unlink themselves, and the linked player's name when an admin does it. */
    private void unlink(CommandSource source, UUID playerUuid, String targetName) {
        runtime.unlink(playerUuid).whenComplete((result, error) -> {
            if (error != null) {
                sendBusy(source);
                return;
            }
            switch (result.type()) {
                case UNLINKED -> {
                    if (targetName == null) {
                        DiscordMessages.send(
                                source,
                                "discord_unlink_success",
                                "<green>Discord-акаунт відв'язано.</green>",
                                Map.of()
                        );
                    } else {
                        DiscordMessages.send(
                                source,
                                "discord_admin_unlink_success",
                                "<green>Discord-акаунт гравця</green> <white>{player}</white> <green>відв'язано.</green>",
                                Map.of("player", DiscordSanitizer.forMinecraft(targetName, 80))
                        );
                    }
                }
                case NOT_LINKED -> {
                    if (targetName == null) {
                        DiscordMessages.send(
                                source,
                                "discord_status_unlinked",
                                "<gray>Discord-акаунт не прив'язано.</gray>",
                                Map.of()
                        );
                    } else {
                        sendTargetNotLinked(source, targetName);
                    }
                }
                case ROLE_FAILED -> DiscordMessages.send(
                        source,
                        "discord_unlink_role_failed",
                        "<red>Не вдалося зняти Discord-роль. Прив'язку залишено без змін.</red>",
                        Map.of()
                );
                default -> DiscordMessages.send(
                        source,
                        "discord_link_error",
                        "<red>Не вдалося змінити прив'язку. Спробуйте пізніше.</red>",
                        Map.of()
                );
            }
        });
    }

    private void usage(Player player) {
        DiscordMessages.send(
                player,
                "discord_usage",
                "<gold>Використання:</gold> <white>/discord link|unlink|status</white>",
                Map.of()
        );
    }

    private void sendTargetNotLinked(CommandSource source, String playerName) {
        DiscordMessages.send(
                source,
                "discord_admin_not_linked",
                "<gray>Гравець</gray> <white>{player}</white> <gray>не має прив'язки Discord.</gray>",
                Map.of("player", DiscordSanitizer.forMinecraft(playerName, 80))
        );
    }

    private void sendBusy(CommandSource source) {
        DiscordMessages.send(
                source,
                "discord_link_busy",
                "<yellow>Сервіс прив'язки зараз зайнятий. Спробуйте пізніше.</yellow>",
                Map.of()
        );
    }
}
