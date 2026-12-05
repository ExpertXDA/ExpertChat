package ru.expertchat.voice;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.UUID;

enum CallMessages {
    ONLY_PLAYERS("Only players can use this command.", "Эта команда доступна только игрокам."),
    NO_PERMISSION("You do not have permission to use this command.", "У тебя нет прав на эту команду."),
    UNAVAILABLE("Calls require ExpertBridge multimedia or Simple Voice Chat with groups enabled.",
            "Для звонков нужен ExpertBridge с мультимедиа или Simple Voice Chat с включёнными группами."),
    DISABLED("Calls are disabled on this server.", "Звонки на этом сервере отключены."),
    MUTED("You are restricted from calls.", "Тебе запрещено участвовать в звонках."),
    NO_GROUP_PERMISSION("You need the voicechat.groups permission.", "Для звонков нужно право voicechat.groups."),
    NO_CONNECTION("Connect with a compatible voice client before joining a call.", "Подключись с совместимым голосовым клиентом, чтобы участвовать в звонках."),
    BUSY("Finish your current call or invitation first.", "Сначала заверши текущий звонок или разберись с приглашением."),
    TARGET_BUSY("That player is busy.", "Этот игрок занят."),
    TARGET_UNAVAILABLE("This player is unavailable for calls.", "Этот игрок сейчас недоступен для звонка."),
    COOLDOWN("Wait before sending another invitation.", "Подожди немного перед следующим приглашением."),
    CALL_COOLDOWN("Calls are starting too quickly. Wait before starting another call.",
            "Звонки начинаются слишком часто. Подожди перед следующим звонком."),
    INCOMING_PERSONAL("Incoming call", "Входящий звонок"),
    INCOMING_GROUP("Group call invitation", "Приглашение в групповой звонок"),
    PERSONAL_INVITATION("%s is calling you. ", "%s звонит тебе. "),
    GROUP_INVITATION("%s invited you to a group call. ", "%s зовёт тебя в групповой звонок. "),
    ACCEPT("Accept", "Принять"),
    DECLINE("Decline", "Отклонить"),
    INVITED("Invitation sent to %s.", "Приглашение отправлено игроку %s."),
    NO_INVITATION("No pending invitation.", "У тебя нет этого приглашения."),
    NO_OUTGOING("No outgoing invitation.", "У тебя нет исходящего приглашения."),
    INVITATION_CANCELLED("Call invitation cancelled.", "Приглашение отменено."),
    INVITATION_DECLINED("Call invitation declined.", "Приглашение отклонено."),
    INVITATION_EXPIRED("The call invitation expired.", "Время ожидания ответа истекло."),
    MISSED("Missed call from %s.", "Пропущенный звонок от %s."),
    CALL_STARTED("Call connected.", "Звонок подключён."),
    GROUP_STARTED("Group call started. Invite someone with /call invite <player>.",
            "Групповой звонок создан. Пригласи кого-нибудь через /call invite <игрок>."),
    GROUP_REQUIRED("Start or join a group call first.", "Сначала создай групповой звонок или присоединись к нему."),
    GROUP_FULL("The group has no free invite slots.", "Свободных мест в звонке нет."),
    NOT_ORGANIZER("Only the call organizer can do this.", "Это может сделать только организатор звонка."),
    NO_CALL("You are not in a call.", "Ты сейчас вне звонка."),
    NOT_MEMBER("That player is not another participant of this call.", "Среди остальных участников звонка нет этого игрока."),
    CONNECT_FAILED("The voice provider could not connect everyone to the call.", "Голосовой сервис не смог подключить участников к звонку."),
    JOINED("%s joined the call.", "%s присоединился к звонку."),
    LEFT("%s left the call.", "%s вышел из звонка."),
    YOU_LEFT("You left the call.", "Ты вышел из звонка."),
    REMOVED("The organizer removed you from the call.", "Организатор исключил тебя из звонка."),
    ORGANIZER("%s is now the call organizer.", "%s теперь организатор звонка."),
    ENDED("Call ended.", "Звонок завершён."),
    STATUS("Participants (%s s): %s", "Участники (%s с): %s"),
    UNKNOWN_MEMBER("Hidden player", "Скрытый игрок"),
    ADMIN_STATUS("Voice groups ready: %s. Calls: %s. Invitations: %s.", "Голосовые группы доступны: %s. Звонков: %s. Приглашений: %s."),
    ADMIN_ENDED("Call ended by a moderator.", "Модератор завершил звонок."),
    ADMIN_HELP("/call admin list, /call admin join <player or ID>, /call admin kick <player>, /call admin end <player or ID>",
            "/call admin list, /call admin join <игрок или ID>, /call admin kick <игрок>, /call admin end <игрок или ID>"),
    ADMIN_ROOM("%s · %s", "%s · %s"),
    ADMIN_JOINING("Moderator %s is joining this call.", "Модератор %s входит в звонок."),
    ADMIN_JOIN_FAILED("The moderator could not join this call.", "Модератору не удалось войти в звонок."),
    ADMIN_REMOVED("A moderator removed you from the call.", "Модератор исключил тебя из звонка."),
    ADMIN_KICKED("Removed %s from the call.", "Игрок %s исключён из звонка."),
    HELP("/call <player>, /call group, /call accept, /call decline, /call cancel, /call invite <player>, /call leave, /call end, /call kick <player>, /call transfer <player>, /call status",
            "/call <игрок>, /call group, /call accept, /call decline, /call cancel, /call invite <игрок>, /call leave, /call end, /call kick <игрок>, /call transfer <игрок>, /call status");

    private final String english;
    private final String russian;

    CallMessages(String english, String russian) {
        this.english = english;
        this.russian = russian;
    }

    String localized(CommandSender sender, Object... args) {
        boolean ru = sender instanceof Player player && player.locale().getLanguage().equals("ru");
        return (ru ? russian : english).formatted(args);
    }

    void send(CommandSender sender, Object... args) {
        sender.sendMessage(prefix().append(Component.text(localized(sender, args), NamedTextColor.GRAY)));
    }

    void invite(Player target, String inviter, UUID invitation) {
        target.sendMessage(prefix()
                .append(Component.text(localized(target, inviter), NamedTextColor.WHITE))
                .append(button(ACCEPT.localized(target), "accept", invitation, NamedTextColor.GREEN))
                .append(Component.space())
                .append(button(DECLINE.localized(target), "decline", invitation, NamedTextColor.RED)));
    }

    private static Component prefix() {
        return Component.text("[ExpertChat] ", NamedTextColor.LIGHT_PURPLE);
    }

    private static Component button(String text, String action, UUID invitation, NamedTextColor color) {
        return Component.text("[" + text + "]", color)
                .clickEvent(ClickEvent.runCommand("/expertchat:call " + action + " " + invitation));
    }
}
