package ru.expertchat.bridge;

import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

/** Public ExpertBridge ABI used by the optional adapter. Paper supplies the API class loader. */
final class BridgeUi {
    private static final int WINDOW_SCHEMA = 20;

    private final ClassLoader loader;
    private final Class<?> actionId;
    private final Class<?> api;
    private final Class<?> document;
    private final Class<?> kind;
    private final Class<?> builder;
    private final Class<?> node;
    private final Class<?> option;
    private final Class<?> presentation;
    private final Class<?> uis;
    private final Class<?> owner;
    private final Class<?> capabilities;
    private final Class<?> action;
    private final Class<?> ready;
    private final Class<?> closed;
    private final Class<?> inputEvent;
    private final Object service;
    private final Object uiService;

    BridgeUi(Plugin bridge) throws ReflectiveOperationException {
        loader = bridge.getClass().getClassLoader();
        actionId = type("ActionId");
        api = type("ExpertBridgeApi");
        document = type("UiDocument");
        kind = type("UiDocument$Kind");
        builder = type("UiNodes$Builder");
        node = type("UiDocument$Node");
        option = type("UiDocument$Option");
        presentation = type("UiPresentation");
        uis = type("Uis");
        owner = type("Uis$Owner");
        capabilities = type("UiCapabilities");
        action = type("Uis$Action");
        ready = type("Uis$Ready");
        closed = type("Uis$Closed");
        inputEvent = type("InputEvent");
        service = Bukkit.getServicesManager().load(api);
        if (service == null || !Boolean.TRUE.equals(call(api, service, "hasUis"))) {
            throw new IllegalStateException("ExpertBridge UI service is unavailable");
        }
        uiService = call(api, service, "uis");
    }

    Object register() {
        return call(uis, uiService, "register", String.class, "expertchat");
    }

    AutoCloseable bindOpen(Consumer<UUID> open) throws ReflectiveOperationException {
        Class<?> input = type("BridgeInput");
        Class<?> definition = type("ActionDefinition");
        Class<?> eventType = type("EventType");
        Class<?> scope = type("Scope");
        Class<?> handle = type("ActionHandle");
        Object action = definition.getConstructor(actionId, String.class, String.class, String.class,
                        Set.class, List.class, scope)
                .newInstance(id("open"), "ExpertChat", "Open chat history", "Open ExpertChat",
                        Set.of(eventType.getField("PRESS").get(null)), List.of(), scope.getField("BACKEND").get(null));
        action = invoke(definition, action, "localized",
                new Class<?>[]{String.class, String.class, String.class, String.class},
                "ru_ru", "ExpertChat", "Открыть историю чата", "Открыть ExpertChat");
        Object bridgeInput = call(api, service, "input");
        AutoCloseable binding = (AutoCloseable) call(input, bridgeInput, "action", definition, action);
        try {
            Consumer<Object> listener = event -> {
                if (!Boolean.TRUE.equals(call(inputEvent, event, "synthetic"))) {
                    open.accept((UUID) call(inputEvent, event, "player"));
                }
            };
            call(handle, binding, "onInput", Consumer.class, listener);
            return binding;
        } catch (RuntimeException failure) {
            dispose(binding);
            throw failure;
        }
    }

    void grant(AutoCloseable binding, UUID player, boolean available) {
        call(binding.getClass(), binding, available ? "grant" : "revoke", UUID.class, player);
    }

    AutoCloseable listen(Object ownerInstance, String callback, Consumer<Object> listener) {
        return (AutoCloseable) call(owner, ownerInstance, callback, Consumer.class, listener);
    }

    UUID player(Object event, String eventName) {
        return (UUID) call(eventType(eventName), event, "player");
    }

    UUID session(Object event, String eventName) {
        return (UUID) call(eventType(eventName), event, "session");
    }

    String actionKey(Object event) {
        return (String) call(action, event, "key");
    }

    String actionValue(Object event) {
        return (String) call(action, event, "value");
    }

    private Class<?> eventType(String event) {
        return switch (event) {
            case "action" -> action;
            case "ready" -> ready;
            case "close" -> closed;
            default -> throw new IllegalArgumentException("Unknown UI event " + event);
        };
    }

    Optional<?> capabilities(UUID player) {
        return (Optional<?>) call(uis, uiService, "capabilities", UUID.class, player);
    }

    boolean supports(Object peer, Object candidate) {
        return Boolean.TRUE.equals(call(capabilities, peer, "supports", document, candidate));
    }

    UUID open(Object ownerInstance, UUID player, Object candidate) {
        return (UUID) invoke(owner, ownerInstance, "open", new Class<?>[]{UUID.class, document}, player, candidate);
    }

    boolean update(Object ownerInstance, UUID player, UUID session, Object candidate) {
        return Boolean.TRUE.equals(invoke(owner, ownerInstance, "update",
                new Class<?>[]{UUID.class, UUID.class, document}, player, session, candidate));
    }

    void close(Object ownerInstance, UUID player, UUID session) {
        invoke(owner, ownerInstance, "close", new Class<?>[]{UUID.class, UUID.class}, player, session);
    }

    Object document(Object root) throws ReflectiveOperationException {
        return document.getConstructor(actionId, int.class, node).newInstance(id("history"), WINDOW_SCHEMA, root);
    }

    Object option(String id, String label) throws ReflectiveOperationException {
        return option.getConstructor(String.class, String.class, boolean.class).newInstance(id, label, true);
    }

    Object node(String key, String kindName, int width, int height, String text, String actionName,
                List<?> children, List<?> options, String selected) throws ReflectiveOperationException {
        Object nodeBuilder = invoke(type("UiNodes"), null, "node", new Class<?>[]{String.class, kind},
                key, kind.getField(kindName).get(null));
        invoke(builder, nodeBuilder, "size", new Class<?>[]{double.class, double.class}, (double) width, (double) height);
        call(builder, nodeBuilder, "text", String.class, text);
        if (actionName != null) {
            call(builder, nodeBuilder, "action", actionId, id(actionName));
        }
        if (options != null) {
            invoke(builder, nodeBuilder, "choices", new Class<?>[]{List.class, String.class}, options, selected);
        }
        if (!children.isEmpty()) {
            Object arguments = Array.newInstance(node, children.size());
            for (int i = 0; i < children.size(); i++) {
                Array.set(arguments, i, children.get(i));
            }
            call(builder, nodeBuilder, "add", arguments.getClass(), arguments);
        }
        if (key.equals("root")) {
            call(builder, nodeBuilder, "presentation", presentation, presentation.getField("DEFAULTS").get(null));
        }
        if (key.equals("history-content")) {
            invoke(builder, nodeBuilder, "insets", new Class<?>[]{int.class, int.class, int.class, int.class, int.class},
                    2, 1, 4, 1, 4);
        }
        return call(builder, nodeBuilder, "build");
    }

    private Object id(String key) throws ReflectiveOperationException {
        return actionId.getConstructor(String.class).newInstance("expertchat:" + key);
    }

    private Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName("dev.expertbridge.api." + name, false, loader);
    }

    private static Object call(Class<?> type, Object receiver, String name) {
        return invoke(type, receiver, name, new Class<?>[0]);
    }

    private static Object call(Class<?> type, Object receiver, String name, Class<?> parameter, Object value) {
        return invoke(type, receiver, name, new Class<?>[]{parameter}, value);
    }

    private static Object invoke(Class<?> type, Object receiver, String name, Class<?>[] parameters, Object... values) {
        try {
            Method method = type.getMethod(name, parameters);
            return method.invoke(receiver, values);
        } catch (InvocationTargetException exception) {
            if (exception.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (exception.getCause() instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("ExpertBridge " + name, exception.getCause());
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException("ExpertBridge " + name, exception);
        }
    }

    static void dispose(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception exception) {
            throw new IllegalStateException("Cannot close ExpertBridge registration", exception);
        }
    }
}
