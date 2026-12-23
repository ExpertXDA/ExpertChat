package ru.expertchat;

import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import org.bukkit.configuration.ConfigurationSection;
import ru.expertchat.ChatModel.Card;
import ru.expertchat.ChatModel.Message;
import ru.expertchat.ChatModel.Penalty;
import ru.expertchat.ChatModel.Preferences;
import ru.expertchat.ChatModel.Report;
import ru.expertchat.api.ExpertChatApi.Content;
import ru.expertchat.api.ExpertChatApi.Restriction;
import ru.expertchat.voice.CallHistoryEntry;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

final class ChatStorage implements AutoCloseable {
    private static final GsonComponentSerializer JSON = GsonComponentSerializer.gson();
    private static final String MESSAGE_COLUMNS = "m.id,m.destination,m.author,m.author_name,m.peer,m.world,m.kind,m.text,m.body,m.created,m.reply,m.attachment,m.edited,m.deleted,m.pinned,m.extra_media";
    private final ThreadPoolExecutor executor;
    private final Semaphore normalSlots;
    private final Logger logger;
    private final Setup setup;
    private final AtomicBoolean closing = new AtomicBoolean();
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    private Connection connection;
    private volatile boolean ready;

    record Setup(boolean postgres, String url, String user, String password, int queue,
                 long messages, long direct, long cards, long audit) {
        static Setup read(Path directory, ConfigurationSection config) {
            String driver = config.getString("driver", "sqlite");
            boolean postgres = "postgresql".equalsIgnoreCase(driver);
            if (!postgres && !"sqlite".equalsIgnoreCase(driver)) {
                throw new IllegalArgumentException("Invalid storage driver " + driver);
            }
            String filename = config.getString("sqlite-file", "expertchat.sqlite");
            if (!filename.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,80}")) {
                throw new IllegalArgumentException("sqlite-file must be a plain filename");
            }
            String url = postgres ? config.getString("postgresql.url", "") : "jdbc:sqlite:" + directory.resolve(filename);
            int queue = config.getInt("queue-capacity", 2048);
            if (postgres && !url.startsWith("jdbc:postgresql://") || queue < 32 || queue > 65536) {
                throw new IllegalArgumentException("Invalid storage connection or queue capacity");
            }
            return new Setup(postgres, url, config.getString("postgresql.user", ""), config.getString("postgresql.password", ""),
                    queue, retention(config, "messages"), retention(config, "private"),
                    retention(config, "cards"), retention(config, "audit"));
        }

        private static long retention(ConfigurationSection config, String name) {
            int days = config.getInt("retention-days." + name, -1);
            if (days < 1 || days > 3650) {
                throw new IllegalArgumentException("Invalid retention-days." + name);
            }
            return Duration.ofDays(days).toMillis();
        }
    }

    record UserData(Preferences preferences, List<Penalty> penalties) {}
    record Cursor(long created, UUID id) {}
    record DraftKey(UUID player, UUID session, long request) {}
    record DraftWrite(UUID message, boolean created) {}
    record DraftState(Message message, boolean pending) {}
    record DirectPeer(UUID player, String name) {}
    record Space(String id, String label, UUID owner, Set<UUID> members, String description, UUID avatar, Set<UUID> moderators) {
        Space(String id, String label, UUID owner, Set<UUID> members) { this(id, label, owner, members, "", null, Set.of()); }
        Space { members = Set.copyOf(members); moderators = Set.copyOf(moderators); }
    }

    ChatStorage(Setup setup, Logger logger) {
        this.setup = setup;
        this.logger = logger;
        normalSlots = new Semaphore(setup.queue + 1);
        executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), work -> {
            Thread thread = new Thread(work, "ExpertChat-SQL");
            thread.setDaemon(true);
            return thread;
        });
    }

    CompletableFuture<Void> open() {
        return submit(() -> {
            Driver driver = setup.postgres ? new org.postgresql.Driver() : new org.sqlite.JDBC();
            Properties properties = new Properties();
            if (setup.postgres) {
                properties.setProperty("user", setup.user);
                properties.setProperty("password", setup.password);
                properties.setProperty("connectTimeout", "5");
                properties.setProperty("socketTimeout", "10");
            }
            connection = driver.connect(setup.url, properties);
            try (Statement sql = connection.createStatement()) {
                if (!setup.postgres) {
                    sql.execute("PRAGMA journal_mode=WAL");
                    sql.execute("PRAGMA foreign_keys=ON");
                    sql.execute("PRAGMA busy_timeout=5000");
                }
                String bytes = setup.postgres ? "BYTEA" : "BLOB";
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_message (id TEXT PRIMARY KEY,destination TEXT NOT NULL,author TEXT,author_name TEXT NOT NULL,peer TEXT,world TEXT,kind TEXT NOT NULL,text TEXT NOT NULL,search_text TEXT,body TEXT NOT NULL,created BIGINT NOT NULL,reply TEXT,attachment TEXT,edited BIGINT NOT NULL DEFAULT 0,deleted INTEGER NOT NULL DEFAULT 0,pinned INTEGER NOT NULL DEFAULT 0,extra_media TEXT)");
                sql.executeUpdate("CREATE INDEX IF NOT EXISTS ec_message_dest ON ec_message(destination,created,id)");
                sql.executeUpdate("CREATE INDEX IF NOT EXISTS ec_message_created ON ec_message(created)");
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_audience (message TEXT NOT NULL REFERENCES ec_message(id) ON DELETE CASCADE,viewer TEXT NOT NULL,PRIMARY KEY(message,viewer))");
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_draft_receipt (player TEXT NOT NULL,session TEXT NOT NULL,request_id BIGINT NOT NULL,message TEXT NOT NULL REFERENCES ec_message(id) ON DELETE CASCADE,PRIMARY KEY(player,session,request_id))");
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_pending_publication (message TEXT PRIMARY KEY REFERENCES ec_message(id) ON DELETE CASCADE)");
                sql.executeUpdate("CREATE INDEX IF NOT EXISTS ec_audience_viewer ON ec_audience(viewer,message)");
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_pref (player TEXT NOT NULL,setting TEXT NOT NULL,value TEXT NOT NULL,PRIMARY KEY(player,setting))");
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_ignore (player TEXT NOT NULL,target TEXT NOT NULL,PRIMARY KEY(player,target))");
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_identity (player TEXT PRIMARY KEY,name TEXT NOT NULL,lookup TEXT NOT NULL,seen BIGINT NOT NULL)");
                sql.executeUpdate("CREATE INDEX IF NOT EXISTS ec_identity_lookup ON ec_identity(lookup,seen)");
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_card (id TEXT PRIMARY KEY,message TEXT NOT NULL REFERENCES ec_message(id) ON DELETE CASCADE,type TEXT NOT NULL,items " + bytes + " NOT NULL,expires BIGINT NOT NULL)");
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_penalty (id TEXT PRIMARY KEY,player TEXT NOT NULL,kind TEXT NOT NULL,actor TEXT NOT NULL,reason TEXT NOT NULL,created BIGINT NOT NULL,expires BIGINT NOT NULL,revoked_by TEXT,revoked_at BIGINT NOT NULL DEFAULT 0)");
                sql.executeUpdate("CREATE INDEX IF NOT EXISTS ec_penalty_player ON ec_penalty(player,created)");
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_reaction (message TEXT NOT NULL REFERENCES ec_message(id) ON DELETE CASCADE,player TEXT NOT NULL,reaction TEXT NOT NULL,PRIMARY KEY(message,player,reaction))");
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_report (id TEXT PRIMARY KEY,message TEXT NOT NULL,author TEXT NOT NULL,reason TEXT NOT NULL,created BIGINT NOT NULL,handled_by TEXT,UNIQUE(message,author))");
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_audit (created BIGINT NOT NULL,actor TEXT NOT NULL,action TEXT NOT NULL,context TEXT NOT NULL)");
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_call (id TEXT NOT NULL,kind TEXT NOT NULL,organizer TEXT NOT NULL,participants TEXT NOT NULL,invitee TEXT,started BIGINT NOT NULL,ended BIGINT NOT NULL,outcome TEXT NOT NULL)");
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_space (id TEXT PRIMARY KEY,label TEXT NOT NULL,owner TEXT NOT NULL,created BIGINT NOT NULL)");
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_space_info (space TEXT PRIMARY KEY REFERENCES ec_space(id) ON DELETE CASCADE,description TEXT NOT NULL,avatar TEXT)");
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_space_member (space TEXT NOT NULL REFERENCES ec_space(id) ON DELETE CASCADE,player TEXT NOT NULL,role TEXT NOT NULL,accepted INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(space,player))");
                sql.executeUpdate("CREATE TABLE IF NOT EXISTS ec_space_invite (space TEXT NOT NULL REFERENCES ec_space(id) ON DELETE CASCADE,player TEXT NOT NULL,inviter TEXT NOT NULL,created BIGINT NOT NULL,PRIMARY KEY(space,player))");
                sql.executeUpdate("CREATE INDEX IF NOT EXISTS ec_space_member_player ON ec_space_member(player,space)");
            }
            migrateSearchText();
            purgeNow();
            ready = true;
            return null;
        });
    }

    boolean ready() { return ready; }
    int queued() { return executor.getQueue().size(); }

    CompletableFuture<UserData> user(UUID player, String name) {
        return submit(() -> {
            update("INSERT INTO ec_identity(player,name,lookup,seen) VALUES(?,?,?,?) ON CONFLICT(player) DO UPDATE SET name=excluded.name,lookup=excluded.lookup,seen=excluded.seen",
                    player, name, name.toLowerCase(Locale.ROOT), System.currentTimeMillis());
            Map<String, String> values = new HashMap<>();
            Set<UUID> ignored = new HashSet<>();
            try (PreparedStatement sql = sql("SELECT setting,value FROM ec_pref WHERE player=?", player);
                 ResultSet rows = sql.executeQuery()) {
                while (rows.next()) {
                    values.put(rows.getString(1), rows.getString(2));
                }
            }
            try (PreparedStatement sql = sql("SELECT target FROM ec_ignore WHERE player=?", player);
                 ResultSet rows = sql.executeQuery()) {
                while (rows.next()) {
                    ignored.add(UUID.fromString(rows.getString(1)));
                }
            }
            return new UserData(new Preferences(values, ignored), readPenalties(player, 0));
        });
    }

    CompletableFuture<UUID> player(String name) {
        return submit(() -> {
            try (PreparedStatement sql = sql("SELECT player FROM ec_identity WHERE lookup=? ORDER BY seen DESC LIMIT 1", name.toLowerCase(Locale.ROOT));
                 ResultSet rows = sql.executeQuery()) {
                return rows.next() ? uuid(rows.getString(1)) : null;
            }
        });
    }

    CompletableFuture<Integer> preference(UUID player, String key, String value) {
        return submit(() -> update("INSERT INTO ec_pref(player,setting,value) VALUES(?,?,?) ON CONFLICT(player,setting) DO UPDATE SET value=excluded.value",
                player, key, value));
    }

    CompletableFuture<List<Space>> spaces() {
        return submit(() -> {
            Map<String, SpaceBuilder> values = new LinkedHashMap<>();
            try (PreparedStatement sql = sql("SELECT s.id,s.label,s.owner,m.player,i.description,i.avatar,m.role FROM ec_space s JOIN ec_space_member m ON m.space=s.id LEFT JOIN ec_space_info i ON i.space=s.id WHERE m.accepted=1 ORDER BY s.created,s.id");
                 ResultSet rows = sql.executeQuery()) {
                while (rows.next()) {
                    String id = rows.getString(1);
                    String label = rows.getString(2);
                    UUID owner = uuid(rows.getString(3));
                    String description = rows.getString(5);
                    UUID avatar = uuid(rows.getString(6));
                    SpaceBuilder builder = values.computeIfAbsent(id, key -> new SpaceBuilder(key, label, owner,
                            description == null ? "" : description, avatar));
                    UUID member = uuid(rows.getString(4));
                    builder.members.add(member);
                    if ("MODERATOR".equals(rows.getString(7))) builder.moderators.add(member);
                }
            }
            return values.values().stream().map(SpaceBuilder::build).toList();
        });
    }

    CompletableFuture<Space> createSpace(String id, String label, UUID owner) {
        return createSpace(id, label, owner, Set.of());
    }

    CompletableFuture<Space> createSpace(String id, String label, UUID owner, Set<UUID> invitees) {
        return submitReliable(() -> transaction(() -> {
            long now = System.currentTimeMillis();
            update("INSERT INTO ec_space(id,label,owner,created) VALUES(?,?,?,?)", id, label, owner, now);
            update("INSERT INTO ec_space_member(space,player,role,accepted) VALUES(?,?,?,1)", id, owner, "OWNER");
            for (UUID invitee : invitees) {
                update("INSERT INTO ec_space_invite(space,player,inviter,created) VALUES(?,?,?,?)", id, invitee, owner, now);
            }
            return new Space(id, label, owner, Set.of(owner));
        }));
    }

    CompletableFuture<Boolean> inviteSpace(String id, UUID inviter, UUID player) {
        return submitReliable(() -> update("""
                INSERT INTO ec_space_invite(space,player,inviter,created)
                SELECT m.space,?,?,? FROM ec_space_member m
                WHERE m.space=? AND m.player=? AND m.accepted=1 AND m.role IN ('OWNER','MODERATOR')
                  AND NOT EXISTS (SELECT 1 FROM ec_space_member target WHERE target.space=m.space AND target.player=? AND target.accepted=1)
                ON CONFLICT(space,player) DO NOTHING
                """, player, inviter, System.currentTimeMillis(), id, inviter, player) > 0);
    }

    CompletableFuture<Boolean> acceptSpace(String id, UUID player) {
        return submitReliable(() -> transaction(() -> {
            int invited = update("DELETE FROM ec_space_invite WHERE space=? AND player=?", id, player);
            if (invited == 0) return false;
            update("INSERT INTO ec_space_member(space,player,role,accepted) VALUES(?,?,?,1) ON CONFLICT(space,player) DO UPDATE SET accepted=1", id, player, "MEMBER");
            return true;
        }));
    }

    CompletableFuture<Boolean> leaveSpace(String id, UUID player) {
        return submitReliable(() -> transaction(() -> removeSpaceMember(id, player)));
    }

    CompletableFuture<Boolean> declineSpace(String id, UUID player) {
        return submitReliable(() -> update("DELETE FROM ec_space_invite WHERE space=? AND player=?", id, player) > 0);
    }

    CompletableFuture<Boolean> renameSpace(String id, UUID owner, String label) {
        return submitReliable(() -> update("UPDATE ec_space SET label=? WHERE id=? AND owner=?", label, id, owner) > 0);
    }

    CompletableFuture<Boolean> updateSpaceProfile(String id, UUID owner, String label, String description, UUID avatar) {
        return submitReliable(() -> transaction(() -> {
            if (avatar != null) {
                try (var sql = sql("SELECT 1 FROM ec_space_member WHERE space=? AND player=? AND accepted=1", id, avatar);
                     var rows = sql.executeQuery()) {
                    if (!rows.next()) return false;
                }
            }
            if (update("UPDATE ec_space SET label=? WHERE id=? AND owner=?", label, id, owner) == 0) return false;
            update("INSERT INTO ec_space_info(space,description,avatar) VALUES(?,?,?) ON CONFLICT(space) DO UPDATE SET description=excluded.description,avatar=excluded.avatar",
                    id, description, avatar);
            return true;
        }));
    }

    CompletableFuture<Boolean> deleteSpace(String id, UUID owner) {
        return submitReliable(() -> update("DELETE FROM ec_space WHERE id=? AND owner=?", id, owner) > 0);
    }

    CompletableFuture<Boolean> transferSpace(String id, UUID owner, UUID successor) {
        if (owner.equals(successor)) return CompletableFuture.completedFuture(false);
        return submitReliable(() -> transaction(() -> {
            int changed = update("""
                    UPDATE ec_space SET owner=? WHERE id=? AND owner=? AND EXISTS
                        (SELECT 1 FROM ec_space_member WHERE space=? AND player=? AND accepted=1)
                    """, successor, id, owner, id, successor);
            if (changed == 0) return false;
            update("UPDATE ec_space_member SET role='MEMBER' WHERE space=? AND player=?", id, owner);
            update("UPDATE ec_space_member SET role='OWNER' WHERE space=? AND player=?", id, successor);
            return true;
        }));
    }

    CompletableFuture<Boolean> moderateSpace(String id, UUID owner, UUID target, boolean enabled) {
        return submitReliable(() -> transaction(() -> {
            int changed = update("""
                    UPDATE ec_space_member SET role=? WHERE space=? AND player=? AND accepted=1 AND role<>'OWNER'
                        AND EXISTS (SELECT 1 FROM ec_space WHERE id=? AND owner=?)
                    """, enabled ? "MODERATOR" : "MEMBER", id, target, id, owner);
            if (changed > 0 && !enabled) update("DELETE FROM ec_space_invite WHERE space=? AND inviter=?", id, target);
            return changed > 0;
        }));
    }

    CompletableFuture<Boolean> removeSpaceMember(String id, UUID actor, UUID target) {
        if (actor.equals(target)) return CompletableFuture.completedFuture(false);
        return submitReliable(() -> transaction(() -> {
            try (var sql = sql("SELECT role FROM ec_space_member WHERE space=? AND player=? AND accepted=1", id, actor);
                 var rows = sql.executeQuery()) {
                if (!rows.next()) return false;
                String role = rows.getString(1);
                if (!role.equals("OWNER") && !role.equals("MODERATOR")) return false;
                if (role.equals("MODERATOR")) {
                    try (var targetRole = sql("SELECT 1 FROM ec_space_member WHERE space=? AND player=? AND role IN ('OWNER','MODERATOR')", id, target);
                         var targetRows = targetRole.executeQuery()) {
                        if (targetRows.next()) return false;
                    }
                }
            }
            return removeSpaceMember(id, target);
        }));
    }

    private boolean removeSpaceMember(String id, UUID target) throws SQLException {
        boolean removed = update("DELETE FROM ec_space_member WHERE space=? AND player=? AND role<>'OWNER'", id, target) > 0;
        if (removed) update("DELETE FROM ec_space_invite WHERE space=? AND (player=? OR inviter=?)", id, target, target);
        return removed;
    }

    private static final class SpaceBuilder {
        final String id;
        final String label;
        final UUID owner;
        final String description;
        final UUID avatar;
        final Set<UUID> members = new HashSet<>();
        final Set<UUID> moderators = new HashSet<>();
        SpaceBuilder(String id, String label, UUID owner, String description, UUID avatar) {
            this.id = id;
            this.label = label;
            this.owner = owner;
            this.description = description;
            this.avatar = avatar;
        }
        Space build() { return new Space(id, label, owner, members, description, members.contains(avatar) ? avatar : null, moderators); }
    }

    CompletableFuture<Void> channelSelection(UUID player, String channel) {
        return submit(() -> transaction(() -> {
            update("INSERT INTO ec_pref(player,setting,value) VALUES(?, 'channel', ?) ON CONFLICT(player,setting) DO UPDATE SET value=excluded.value",
                    player, channel);
            update("INSERT INTO ec_pref(player,setting,value) VALUES(?, 'mode', 'TOGGLE') ON CONFLICT(player,setting) DO UPDATE SET value=excluded.value",
                    player);
            return null;
        }));
    }

    CompletableFuture<Integer> ignore(UUID player, UUID other, boolean ignored) {
        return submit(() -> ignored
                ? update("INSERT INTO ec_ignore(player,target) VALUES(?,?) ON CONFLICT DO NOTHING", player, other)
                : update("DELETE FROM ec_ignore WHERE player=? AND target=?", player, other));
    }

    CompletableFuture<UUID> save(Message message, Set<UUID> viewers, Card card) {
        return submit(() -> transaction(() -> {
            insertMessage(message, viewers, card);
            return message.id();
        }));
    }

    CompletableFuture<UUID> savePending(Message message, Card card) {
        return submit(() -> transaction(() -> {
            insertMessage(message, Set.of(), card);
            markPending(message.id());
            return message.id();
        }));
    }

    private void insertMessage(Message message, Set<UUID> viewers, Card card) throws SQLException {
        update("INSERT INTO ec_message(id,destination,author,author_name,peer,world,kind,text,search_text,body,created,reply,attachment,extra_media) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                message.id(), message.destination(), message.author(), message.authorName(), message.peer(), message.world(),
                message.kind(), message.text(), searchable(message.text()), JSON.serialize(message.body()), message.created(), message.reply(), message.attachment(),
                message.extraMedia().isEmpty() ? null : message.extraMedia().stream().map(item -> item.kind().name() + ':' + item.id())
                        .collect(java.util.stream.Collectors.joining(",")));
        addAudience(message.id(), viewers);
        if (card != null) {
            update("INSERT INTO ec_card(id,message,type,items,expires) VALUES(?,?,?,?,?)",
                    card.id(), message.id(), card.type(), card.items(), card.expires());
        }
    }

    CompletableFuture<UUID> draftReceipt(DraftKey key) {
        return submit(() -> draftReceiptNow(key));
    }

    CompletableFuture<DraftState> draft(DraftKey key) {
        return submit(() -> {
            String query = "SELECT " + MESSAGE_COLUMNS + ",CASE WHEN p.message IS NULL THEN 0 ELSE 1 END"
                    + " FROM ec_draft_receipt r JOIN ec_message m ON m.id=r.message"
                    + " LEFT JOIN ec_pending_publication p ON p.message=m.id"
                    + " WHERE r.player=? AND r.session=? AND r.request_id=?";
            try (PreparedStatement sql = sql(query, key.player, key.session, key.request);
                 ResultSet rows = sql.executeQuery()) {
                return rows.next() ? new DraftState(message(rows), rows.getInt(17) != 0) : null;
            }
        });
    }

    private UUID draftReceiptNow(DraftKey key) throws SQLException {
        try (PreparedStatement sql = sql("SELECT message FROM ec_draft_receipt WHERE player=? AND session=? AND request_id=?",
                key.player, key.session, key.request); ResultSet rows = sql.executeQuery()) {
            return rows.next() ? uuid(rows.getString(1)) : null;
        }
    }

    CompletableFuture<DraftWrite> saveDraft(DraftKey key, Message message, Card card) {
        return submit(() -> transaction(() -> {
            UUID existing = draftReceiptNow(key);
            if (existing != null) {
                return new DraftWrite(existing, false);
            }
            insertMessage(message, Set.of(key.player), card);
            markPending(message.id());
            int accepted = update("INSERT INTO ec_draft_receipt(player,session,request_id,message) VALUES(?,?,?,?) ON CONFLICT DO NOTHING",
                    key.player, key.session, key.request, message.id());
            if (accepted == 0) {
                update("DELETE FROM ec_message WHERE id=?", message.id());
                return new DraftWrite(draftReceiptNow(key), false);
            }
            return new DraftWrite(message.id(), true);
        }));
    }

    CompletableFuture<UUID> recordAudience(UUID message, Set<UUID> viewers) {
        return submitReliable(() -> transaction(() -> {
            addAudience(message, viewers);
            update("DELETE FROM ec_pending_publication WHERE message=?", message);
            return message;
        }));
    }

    CompletableFuture<Set<UUID>> audience(UUID message) {
        return submit(() -> {
            Set<UUID> result = new HashSet<>();
            try (PreparedStatement sql = sql("SELECT viewer FROM ec_audience WHERE message=?", message);
                 ResultSet rows = sql.executeQuery()) {
                while (rows.next()) result.add(uuid(rows.getString(1)));
            }
            return Set.copyOf(result);
        });
    }

    private void addAudience(UUID message, Set<UUID> viewers) throws SQLException {
        if (viewers.isEmpty()) {
            return;
        }
        try (PreparedStatement sql = sql("INSERT INTO ec_audience(message,viewer) VALUES(?,?) ON CONFLICT DO NOTHING")) {
            for (UUID viewer : viewers) {
                sql.setString(1, message.toString());
                sql.setString(2, viewer.toString());
                sql.addBatch();
            }
            sql.executeBatch();
        }
    }

    private void markPending(UUID message) throws SQLException {
        update("INSERT INTO ec_pending_publication(message) VALUES(?)", message);
    }

    private void migrateSearchText() throws SQLException {
        addMessageColumn("extra_media");
        addMessageColumn("search_text");
        while (true) {
            Map<String, String> page = new HashMap<>();
            try (PreparedStatement sql = sql("SELECT id,text FROM ec_message WHERE search_text IS NULL LIMIT 512");
                 ResultSet rows = sql.executeQuery()) {
                while (rows.next()) {
                    page.put(rows.getString(1), searchable(rows.getString(2)));
                }
            }
            if (page.isEmpty()) return;
            try (PreparedStatement sql = sql("UPDATE ec_message SET search_text=? WHERE id=?")) {
                for (var entry : page.entrySet()) {
                    sql.setString(1, entry.getValue());
                    sql.setString(2, entry.getKey());
                    sql.addBatch();
                }
                sql.executeBatch();
            }
        }
    }

    private void addMessageColumn(String field) throws SQLException {
        if (setup.postgres) {
            update("ALTER TABLE ec_message ADD COLUMN IF NOT EXISTS " + field + " TEXT");
        } else {
            boolean exists;
            try (ResultSet columns = connection.getMetaData().getColumns(null, null, "ec_message", field)) {
                exists = columns.next();
            }
            if (!exists) {
                update("ALTER TABLE ec_message ADD COLUMN " + field + " TEXT");
            }
        }
    }

    private static String searchable(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    CompletableFuture<List<Message>> history(UUID viewer, String destination, Cursor before, String search, int limit) {
        return history(viewer, destination, before, true, search, limit);
    }

    CompletableFuture<List<Message>> history(UUID viewer, String destination, Cursor cursor, boolean older, String search, int limit) {
        return history(viewer, destination, cursor, older, search, limit, "");
    }

    record HistoryBounds(String author, Long since, Long until, String kind) {}

    CompletableFuture<List<Message>> history(UUID viewer, String destination, Cursor cursor, boolean older,
                                             String search, int limit, HistoryBounds bounds) {
        return history(viewer, destination, cursor, older, search, limit, "", bounds);
    }

    CompletableFuture<List<Message>> gallery(UUID viewer, String destination, Cursor cursor, boolean older, int limit) {
        return history(viewer, destination, cursor, older, "", limit,
                " AND ((m.kind IN ('IMAGE','GIF','STICKER') AND m.attachment IS NOT NULL)"
                        + " OR m.extra_media LIKE '%IMAGE:%' OR m.extra_media LIKE '%GIF:%' OR m.extra_media LIKE '%STICKER:%')");
    }

    CompletableFuture<List<Message>> sharedFiles(UUID viewer, String destination, Cursor cursor, int limit) {
        return history(viewer, destination, cursor, true, "", limit,
                " AND ((m.kind='FILE' AND m.attachment IS NOT NULL) OR m.extra_media LIKE '%FILE:%')");
    }

    CompletableFuture<List<Message>> pinnedMessages(UUID viewer, String destination, Cursor cursor, int limit) {
        return history(viewer, destination, cursor, true, "", limit, " AND m.pinned=1");
    }

    CompletableFuture<List<Message>> searchMessages(UUID viewer, List<String> destinations, String filter, int limit) {
        if (destinations.isEmpty() || filter.isBlank()) return CompletableFuture.completedFuture(List.of());
        return submit(() -> {
            String marks = String.join(",", java.util.Collections.nCopies(destinations.size(), "?"));
            String query = "SELECT " + MESSAGE_COLUMNS + " FROM ec_message m JOIN ec_audience a ON m.id=a.message"
                    + " WHERE a.viewer=? AND m.deleted=0 AND m.destination IN (" + marks + ")"
                    + " AND m.search_text LIKE ? ESCAPE '!' ORDER BY m.created DESC,m.id DESC LIMIT ?";
            var arguments = new ArrayList<Object>();
            arguments.add(viewer);
            arguments.addAll(destinations);
            arguments.add(searchPattern(filter));
            arguments.add(limit);
            List<Message> found = new ArrayList<>();
            try (var sql = sql(query, arguments.toArray()); var rows = sql.executeQuery()) {
                while (rows.next()) found.add(message(rows));
            }
            return found;
        });
    }

    private static String searchPattern(String text) {
        return "%" + searchable(text).replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    private CompletableFuture<List<Message>> history(UUID viewer, String destination, Cursor cursor, boolean older,
                                                      String search, int limit, String restriction) {
        return history(viewer, destination, cursor, older, search, limit, restriction, null);
    }

    private CompletableFuture<List<Message>> history(UUID viewer, String destination, Cursor cursor, boolean older,
                                                      String search, int limit, String restriction, HistoryBounds bounds) {
        return submit(() -> {
            StringBuilder query = new StringBuilder("SELECT ").append(MESSAGE_COLUMNS)
                    .append(" FROM ec_message m JOIN ec_audience a ON m.id=a.message WHERE a.viewer=? AND m.destination=? AND m.deleted=0");
            List<Object> args = new ArrayList<>(List.of(viewer, destination));
            query.append(restriction);
            if (bounds != null) {
                if (!bounds.author().isBlank()) {
                    query.append(" AND LOWER(m.author_name) LIKE ? ESCAPE '!'");
                    args.add(searchPattern(bounds.author()));
                }
                if (bounds.since() != null) {
                    query.append(" AND m.created>=?");
                    args.add(bounds.since());
                }
                if (bounds.until() != null) {
                    query.append(" AND m.created<?");
                    args.add(bounds.until());
                }
                if (!bounds.kind().isEmpty()) {
                    query.append(" AND (m.kind=? OR m.extra_media LIKE ?)");
                    args.add(bounds.kind());
                    args.add("%" + bounds.kind() + ":%");
                }
            }
            if (cursor != null) {
                query.append(older ? " AND (m.created<? OR (m.created=? AND m.id<?))"
                        : " AND (m.created>? OR (m.created=? AND m.id>?))");
                args.add(cursor.created);
                args.add(cursor.created);
                args.add(cursor.id);
            }
            if (!search.isBlank()) {
                query.append(" AND m.search_text LIKE ? ESCAPE '!'");
                args.add(searchPattern(search));
            }
            query.append(older ? " ORDER BY m.created DESC,m.id DESC LIMIT ?" : " ORDER BY m.created ASC,m.id ASC LIMIT ?");
            args.add(limit);
            List<Message> history = new ArrayList<>();
            try (PreparedStatement sql = sql(query.toString(), args.toArray()); ResultSet rows = sql.executeQuery()) {
                while (rows.next()) {
                    history.add(message(rows));
                }
            }
            return history;
        });
    }

    CompletableFuture<List<DirectPeer>> directPeers(UUID viewer) {
        return submit(() -> {
            List<DirectPeer> peers = new ArrayList<>();
            String query = "SELECT p.other, i.name FROM (SELECT CASE WHEN m.author=? THEN m.peer ELSE m.author END AS other,"
                    + " MAX(m.created) AS latest FROM ec_message m JOIN ec_audience a ON a.message=m.id"
                    + " WHERE a.viewer=? AND m.peer IS NOT NULL AND m.deleted=0 AND (m.author=? OR m.peer=?)"
                    + " GROUP BY 1) p"
                    + " JOIN ec_identity i ON i.player=p.other ORDER BY p.latest DESC LIMIT 72";
            try (PreparedStatement sql = sql(query, viewer, viewer, viewer, viewer); ResultSet rows = sql.executeQuery()) {
                while (rows.next()) {
                    peers.add(new DirectPeer(uuid(rows.getString(1)), rows.getString(2)));
                }
            }
            return List.copyOf(peers);
        });
    }

    CompletableFuture<Message> visible(UUID viewer, UUID id, boolean moderator) {
        return submit(() -> {
            String origin = "SELECT " + MESSAGE_COLUMNS + " FROM ec_message m WHERE m.id=? AND m.deleted=0";
            try (PreparedStatement sql = moderator ? sql(origin, id) : sql(origin
                    + " AND EXISTS (SELECT 1 FROM ec_audience a WHERE a.message=m.id AND a.viewer=?)", id, viewer);
                 ResultSet rows = sql.executeQuery()) {
                return rows.next() ? message(rows) : null;
            }
        });
    }

    CompletableFuture<Card> card(UUID id) {
        return submit(() -> {
            try (PreparedStatement sql = sql("SELECT message,type,items,expires FROM ec_card WHERE id=? AND expires>?", id, System.currentTimeMillis());
                 ResultSet rows = sql.executeQuery()) {
                return rows.next() ? new Card(id, uuid(rows.getString(1)), rows.getString(2), rows.getBytes(3), rows.getLong(4)) : null;
            }
        });
    }

    CompletableFuture<Integer> edit(UUID id, String text, net.kyori.adventure.text.Component body) {
        return submit(() -> update("UPDATE ec_message SET text=?,search_text=?,body=?,edited=? WHERE id=? AND deleted=0",
                text, searchable(text), JSON.serialize(body), System.currentTimeMillis(), id));
    }

    CompletableFuture<Integer> delete(UUID id) {
        return submit(() -> update("UPDATE ec_message SET deleted=1 WHERE id=? AND deleted=0", id));
    }

    CompletableFuture<Integer> pin(UUID id, boolean pinned) {
        return submit(() -> update("UPDATE ec_message SET pinned=? WHERE id=? AND deleted=0", pinned ? 1 : 0, id));
    }

    CompletableFuture<Integer> react(UUID id, UUID player, String reaction) {
        return submit(() -> transaction(() -> {
            int removed = update("DELETE FROM ec_reaction WHERE message=? AND player=? AND reaction=?", id, player, reaction);
            return removed != 0 ? 0 : update("INSERT INTO ec_reaction(message,player,reaction) SELECT id,?,? FROM ec_message WHERE id=? AND deleted=0", player, reaction, id);
        }));
    }

    CompletableFuture<Map<UUID, String>> reactions(List<UUID> ids) {
        return submit(() -> {
            Map<UUID, String> result = new HashMap<>();
            try (PreparedStatement sql = sql("SELECT reaction,COUNT(*) FROM ec_reaction WHERE message=? GROUP BY reaction ORDER BY COUNT(*) DESC,reaction LIMIT 12")) {
                for (UUID id : ids) {
                    sql.setString(1, id.toString());
                    try (ResultSet rows = sql.executeQuery()) {
                        List<String> reactions = new ArrayList<>();
                        while (rows.next()) {
                            reactions.add(rows.getString(1) + " ×" + rows.getInt(2));
                        }
                        result.put(id, String.join("  ", reactions));
                    }
                }
            }
            return result;
        });
    }

    CompletableFuture<Integer> addPenalty(Penalty penalty) {
        return submit(() -> update("INSERT INTO ec_penalty(id,player,kind,actor,reason,created,expires) VALUES(?,?,?,?,?,?,?)",
                penalty.id(), penalty.player(), penalty.kind(), penalty.actor(), penalty.reason(), penalty.created(), penalty.expires()));
    }

    CompletableFuture<Integer> revokePenalty(UUID player, Restriction kind, String actor) {
        return submit(() -> update("UPDATE ec_penalty SET revoked_by=?,revoked_at=? WHERE player=? AND kind=? AND revoked_at=0 AND (expires=0 OR expires>?)",
                actor, System.currentTimeMillis(), player, kind, System.currentTimeMillis()));
    }

    CompletableFuture<List<Penalty>> penalties(UUID player) { return submit(() -> readPenalties(player, 50)); }

    private List<Penalty> readPenalties(UUID player, int limit) throws SQLException {
        String query = "SELECT id,kind,actor,reason,created,expires,revoked_by,revoked_at FROM ec_penalty WHERE player=?";
        List<Penalty> values = new ArrayList<>();
        try (PreparedStatement sql = limit == 0 ? sql(query + " AND revoked_at=0 AND (expires=0 OR expires>?)", player, System.currentTimeMillis())
                : sql(query + " ORDER BY created DESC LIMIT ?", player, limit);
             ResultSet rows = sql.executeQuery()) {
            while (rows.next()) {
                values.add(new Penalty(uuid(rows.getString(1)), player, Restriction.valueOf(rows.getString(2)),
                        rows.getString(3), rows.getString(4), rows.getLong(5), rows.getLong(6), rows.getString(7), rows.getLong(8)));
            }
        }
        return values;
    }

    CompletableFuture<Integer> report(Report report) {
        return submit(() -> update("INSERT INTO ec_report(id,message,author,reason,created) VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING",
                report.id(), report.message(), report.author(), report.reason(), report.created()));
    }

    CompletableFuture<List<Report>> reports() {
        return submit(() -> {
            List<Report> values = new ArrayList<>();
            try (PreparedStatement sql = sql("SELECT id,message,author,reason,created,handled_by FROM ec_report WHERE handled_by IS NULL ORDER BY created ASC LIMIT 30");
                 ResultSet rows = sql.executeQuery()) {
                while (rows.next()) {
                    values.add(new Report(uuid(rows.getString(1)), uuid(rows.getString(2)), uuid(rows.getString(3)),
                            rows.getString(4), rows.getLong(5), rows.getString(6)));
                }
            }
            return values;
        });
    }

    CompletableFuture<Integer> handleReport(UUID id, String actor) {
        return submit(() -> update("UPDATE ec_report SET handled_by=? WHERE id=? AND handled_by IS NULL", actor, id));
    }

    CompletableFuture<Integer> audit(String actor, String action, String context) {
        return submit(() -> update("INSERT INTO ec_audit(created,actor,action,context) VALUES(?,?,?,?)",
                System.currentTimeMillis(), actor, action, context));
    }

    CompletableFuture<Integer> call(CallHistoryEntry entry) {
        return submit(() -> update("INSERT INTO ec_call(id,kind,organizer,participants,invitee,started,ended,outcome) VALUES(?,?,?,?,?,?,?,?)",
                entry.id(), entry.kind(), entry.organizer(), String.join(",", entry.participants().stream().map(UUID::toString).sorted().toList()),
                entry.invitee(), entry.startedAt().toEpochMilli(), entry.endedAt().toEpochMilli(), entry.outcome()));
    }

    CompletableFuture<List<CallHistoryEntry>> callHistory(UUID viewer) {
        return submit(() -> {
            var history = new ArrayList<CallHistoryEntry>();
            try (var query = sql("SELECT id,kind,organizer,participants,invitee,started,ended,outcome FROM ec_call "
                    + "WHERE organizer=? OR invitee=? OR (',' || participants || ',') LIKE ? ORDER BY ended DESC,id DESC LIMIT 40",
                    viewer, viewer, "%," + viewer + ",%"); var rows = query.executeQuery()) {
                while (rows.next()) {
                    String joined = rows.getString(4);
                    var participants = new HashSet<UUID>();
                    if (joined != null && !joined.isEmpty()) for (String id : joined.split(",")) participants.add(UUID.fromString(id));
                    history.add(new CallHistoryEntry(uuid(rows.getString(1)), CallHistoryEntry.Kind.valueOf(rows.getString(2)),
                            uuid(rows.getString(3)), participants, uuid(rows.getString(5)),
                            java.time.Instant.ofEpochMilli(rows.getLong(6)), java.time.Instant.ofEpochMilli(rows.getLong(7)),
                            CallHistoryEntry.Outcome.valueOf(rows.getString(8))));
                }
            }
            return List.copyOf(history);
        });
    }

    CompletableFuture<Void> purge() { return submit(() -> { purgeNow(); return null; }); }

    private void purgeNow() throws SQLException {
        long now = System.currentTimeMillis();
        update("DELETE FROM ec_card WHERE expires<=? OR message IN (SELECT id FROM ec_message WHERE created<?)", now, now - setup.cards);
        update("DELETE FROM ec_message WHERE (peer IS NULL AND created<?) OR (peer IS NOT NULL AND created<?)", now - setup.messages, now - setup.direct);
        update("DELETE FROM ec_audit WHERE created<?", now - setup.audit);
        update("DELETE FROM ec_call WHERE ended<?", now - setup.audit);
        update("DELETE FROM ec_report WHERE created<? AND handled_by IS NOT NULL", now - setup.audit);
        update("DELETE FROM ec_penalty WHERE (revoked_at>0 AND revoked_at<?) OR (expires>0 AND expires<?)", now - setup.audit, now - setup.audit);
    }

    private static UUID uuid(String value) { return value == null ? null : UUID.fromString(value); }

    private static Message message(ResultSet row) throws SQLException {
        return new Message(uuid(row.getString(1)), row.getString(2), uuid(row.getString(3)), row.getString(4),
                uuid(row.getString(5)), row.getString(6), Content.valueOf(row.getString(7)), row.getString(8),
                JSON.deserialize(row.getString(9)), row.getLong(10), uuid(row.getString(11)), uuid(row.getString(12)),
                row.getLong(13), row.getInt(14) != 0, row.getInt(15) != 0, decodeMedia(row.getString(16)));
    }

    private static List<ChatModel.Media> decodeMedia(String value) {
        if (value == null || value.isBlank()) return List.of();
        return java.util.Arrays.stream(value.split(",")).map(entry -> {
            String[] parts = entry.split(":", 2);
            return new ChatModel.Media(UUID.fromString(parts[1]), Content.valueOf(parts[0]));
        }).toList();
    }

    private int update(String query, Object... args) throws SQLException {
        try (PreparedStatement sql = sql(query, args)) {
            return sql.executeUpdate();
        }
    }

    private PreparedStatement sql(String query, Object... args) throws SQLException {
        if (connection == null) {
            throw new SQLException("ExpertChat storage is closed");
        }
        PreparedStatement sql = connection.prepareStatement(query);
        try {
            for (int i = 0; i < args.length; i++) {
                Object value = args[i];
                if (value == null || value instanceof String || value instanceof UUID || value instanceof Enum<?>) {
                    sql.setString(i + 1, value == null ? null : value.toString());
                } else {
                    sql.setObject(i + 1, value);
                }
            }
            return sql;
        } catch (SQLException failure) {
            sql.close();
            throw failure;
        }
    }

    private <T> T transaction(Callable<T> action) throws Exception {
        connection.setAutoCommit(false);
        try {
            T value = action.call();
            connection.commit();
            return value;
        } catch (Exception failure) {
            try {
                connection.rollback();
            } catch (SQLException rollback) {
                failure.addSuppressed(rollback);
            }
            throw failure;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private <T> CompletableFuture<T> submit(Callable<T> work) {
        if (!normalSlots.tryAcquire()) {
            return CompletableFuture.failedFuture(new RejectedExecutionException("ExpertChat storage queue is full"));
        }
        return submitReserved(work);
    }

    private <T> CompletableFuture<T> submitReserved(Callable<T> work) {
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                try {
                    future.complete(work.call());
                } catch (Exception | LinkageError failure) {
                    future.completeExceptionally(failure);
                } finally {
                    normalSlots.release();
                }
            });
        } catch (RejectedExecutionException failure) {
            normalSlots.release();
            future.completeExceptionally(failure);
        }
        return future;
    }

    private <T> CompletableFuture<T> submitReliable(Callable<T> work) {
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                int attempts = 0;
                while (true) {
                    try {
                        future.complete(work.call());
                        return;
                    } catch (Exception | LinkageError failure) {
                        attempts++;
                        if (closing.get()) {
                            future.completeExceptionally(failure);
                            return;
                        }
                        if (attempts == 1 || attempts % 60 == 0) {
                            logger.log(Level.WARNING, "Could not finalize ExpertChat message audience; retrying", failure);
                        }
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            future.completeExceptionally(interrupted);
                            return;
                        }
                    }
                }
            });
        } catch (RejectedExecutionException failure) {
            future.completeExceptionally(failure);
        }
        return future;
    }

    CompletableFuture<Void> closeAsync() {
        if (!closing.compareAndSet(false, true)) {
            return closed;
        }
        ready = false;
        executor.shutdown();
        Thread drain = new Thread(() -> {
            try {
                while (!executor.awaitTermination(1, TimeUnit.SECONDS)) {
                    // Pending transactions finish before the connection is closed.
                }
                if (connection != null) {
                    connection.close();
                }
                closed.complete(null);
            } catch (SQLException failure) {
                logger.log(Level.WARNING, "Could not close ExpertChat storage", failure);
                closed.completeExceptionally(failure);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                closed.completeExceptionally(interrupted);
            }
        }, "ExpertChat-SQL-close");
        drain.setDaemon(true);
        drain.start();
        return closed;
    }

    @Override public void close() { closeAsync(); }
}
