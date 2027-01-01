package crescendo.player;

import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Collection;
import java.util.List;

/**
 * The Telegram-API pieces {@link PlayerActions} sends and reads, reached by name instead of by
 * type. 13.5.0 regenerated the TL schema (upstream "update to 13.5.0" c69bb4cd1, 2026-12-30):
 * the types these actions use left TLRPC's nested classes for top-level org.telegram.tlgen
 * ones, and the old names are gone from the APK rather than deprecated in it:
 *
 * <pre>
 *   up to 13.2.2                              13.5.0
 *   TLRPC.Chat                                tlgen.TLGen_Chat
 *   TLRPC.UserFull                            tlgen.TLGen_UserFull
 *   TLRPC.messages_Messages                   tlgen.TLGen_messages_Messages
 *   TLRPC.TL_account_saveMusic                tlgen.TLMethod_account_saveMusic
 *   TLRPC.TL_messages_getMessages             tlgen.TLMethod_messages_getMessages
 *   TLRPC.TL_channels_getMessages             tlgen.TLMethod_channels_getMessages
 *   TLRPC.TL_inputDocument                    tlgen.TLGen_InputDocument_inputDocument
 *   TLRPC.TL_inputMessageID                   tlgen.TLGen_InputMessage_inputMessageID
 *   sendRequest(TLObject, RequestDelegate)    sendRequest(TLMethod&lt;?&gt;, RequestDelegate)
 * </pre>
 *
 * A typed reference is wrong on one side of that line whichever jar built it. The old names
 * (every build up to 1.12.691) load on 13.5.0 and throw NoClassDefFoundError the first time one
 * of these actions runs - Android resolves a class at its first use, which is why the plugin
 * reads as working there until a "Save to my profile" or a group's "Show in chat". The new
 * names would fail the 12.x compat pass and throw on every host before 13.5.0. So nothing here
 * names a moved type in bytecode: each is resolved at run time under both names (the Phase 162
 * rule - plugin-owned stand-ins over host members whose type can move), and the sendRequest
 * overload is picked by what the built request actually is.
 *
 * The logic is the app's own (com.exteragram.messenger.player.PlayerActions, 13.5.0). The save
 * request's document comes from getInputDocument, and the refetch branches on the message's
 * channel id: a basic group has a negative dialog id and no channel, so the dialog-id branch
 * this file replaces asked channels.getMessages for it (upstream "fix basic group music
 * refetch", 5196b8c8e).
 *
 * Everything else stays typed because it is identical on all four compile jars (12.x, 13.1.1,
 * 13.2.2, 13.5.0): MessagesController, MessagesStorage, ConnectionsManager, TLRPC.Document,
 * TLRPC.Message, TLRPC.TL_error, RequestDelegate and TLObject.FLAG_21.
 */
final class HostTl {

    private static final String TAG = "tl";

    private HostTl() {
    }

    interface MessageCallback {
        void onMessage(TLRPC.Message message);
    }

    /** A lookup this host cannot answer; the caller decides what the missing action costs it. */
    static final class Unavailable extends RuntimeException {
        Unavailable(String what, Throwable cause) {
            super(what + " failed on this host: " + cause, cause);
        }
    }

    // ----------------------------------------------------------------- show in chat

    /**
     * The channel a migrated group's history moved to (the app's showInChat reads
     * chat.migrated_to.channel_id), 0 when the chat did not migrate.
     */
    static long migratedToChannelId(int account, long chatId) {
        try {
            Object chat = MessagesController.class.getMethod("getChat", Long.class)
                    .invoke(MessagesController.getInstance(account), chatId);
            Object migratedTo = chat == null ? null : field(chat, "migrated_to").get(chat);
            return migratedTo == null ? 0L : field(migratedTo, "channel_id").getLong(migratedTo);
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new Unavailable("migratedToChannelId", e);
        }
    }

    // ------------------------------------------------------------- save to profile

    /** account.saveMusic for the document (the app's saveToProfile request). */
    static void saveMusic(int account, TLRPC.Document document, boolean save, RequestDelegate callback) {
        try {
            Object inputDocument = MessagesController.class.getMethod("getInputDocument", TLRPC.Document.class)
                    .invoke(MessagesController.getInstance(account), document);
            Class<?> requestClass = tl("TL_account_saveMusic", "TLMethod_account_saveMusic");
            Object request = requestClass.getConstructor().newInstance();
            field(requestClass, "unsave").setBoolean(request, !save);
            field(requestClass, "id").set(request, inputDocument);
            send(account, request, callback);
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new Unavailable("saveMusic", e);
        }
    }

    /**
     * The app's write-back after a save: the own profile row's saved-music flag and document,
     * then the storage write and the profileMusicUpdated notification. A no-op when the host
     * holds no UserFull for the account yet (the app's own null check). UI thread, as the app's.
     */
    static void syncOwnProfileMusic(int account, TLRPC.Document document, boolean save) {
        try {
            long selfId = UserConfig.getInstance(account).getClientUserId();
            Object userInfo = MessagesController.class.getMethod("getUserFull", long.class)
                    .invoke(MessagesController.getInstance(account), selfId);
            if (userInfo == null) {
                return;
            }
            Field flags2 = field(userInfo, "flags2");
            Field savedMusic = field(userInfo, "saved_music");
            if (save) {
                flags2.setInt(userInfo, flags2.getInt(userInfo) | TLObject.FLAG_21);
                savedMusic.set(userInfo, document);
            } else if (savedMusic.get(userInfo) instanceof TLRPC.Document
                    && ((TLRPC.Document) savedMusic.get(userInfo)).id == document.id) {
                flags2.setInt(userInfo, flags2.getInt(userInfo) & ~TLObject.FLAG_21);
                savedMusic.set(userInfo, null);
            }
            Method updateUserInfo = updateUserInfoFor(userInfo.getClass());
            if (updateUserInfo == null) {
                throw new NoSuchMethodException("MessagesStorage.updateUserInfo(" + userInfo.getClass().getName() + ", boolean)");
            }
            updateUserInfo.invoke(MessagesStorage.getInstance(account), userInfo, true);
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.profileMusicUpdated, selfId);
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new Unavailable("syncOwnProfileMusic", e);
        }
    }

    // ---------------------------------------------------------------------- refetch

    /**
     * messages.getMessages or channels.getMessages for one message (the app's refetchMessage),
     * answered on the request's thread with the message or null: not found, another response
     * type, an error, or an answer this host does not lay out as expected.
     */
    static void fetchMessage(int account, MessageObject messageObject, MessageCallback callback) {
        try {
            int messageId = messageObject.getId();
            long channelId = messageObject.messageOwner != null ? messageObject.getChannelId() : 0;
            boolean channel = channelId != 0;
            Class<?> requestClass = channel
                    ? tl("TL_channels_getMessages", "TLMethod_channels_getMessages")
                    : tl("TL_messages_getMessages", "TLMethod_messages_getMessages");
            Object request = requestClass.getConstructor().newInstance();
            if (channel) {
                field(requestClass, "channel").set(request, MessagesController.class
                        .getMethod("getInputChannel", long.class).invoke(null, channelId));
            }
            Field id = field(requestClass, "id");
            ((Collection<Object>) id.get(request)).add(inputMessage(id, messageId));
            Class<?> messagesClass = tl("messages_Messages", "TLGen_messages_Messages");
            send(account, request, (response, error) -> {
                TLRPC.Message found = null;
                try {
                    if (messagesClass.isInstance(response)) {
                        List<?> messages = (List<?>) field(response, "messages").get(response);
                        for (int i = 0; i < messages.size(); i++) {
                            TLRPC.Message message = (TLRPC.Message) messages.get(i);
                            if (message.id == messageId) {
                                found = message;
                                break;
                            }
                        }
                    }
                } catch (ReflectiveOperationException e) {
                    LyricsLog.warn(TAG, "the getMessages answer could not be read: " + e);
                }
                callback.onMessage(found);
            });
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new Unavailable("fetchMessage", e);
        }
    }

    /**
     * One entry of the getMessages id list. Up to 13.2.2 the list held plain ints; 13.5.0 asks
     * with input-message objects and grew MessagesController.getInputMessage(int) for them. The
     * helper's presence says which, and a list whose declared element type fits neither fails
     * here instead of sending the wrong wire type.
     */
    private static Object inputMessage(Field id, int messageId) throws ReflectiveOperationException {
        Method getInputMessage;
        try {
            getInputMessage = MessagesController.class.getMethod("getInputMessage", int.class);
        } catch (NoSuchMethodException legacy) {
            return messageId;
        }
        Class<?> element = elementType(id);
        if (element != null && element != Integer.class && !element.isAssignableFrom(getInputMessage.getReturnType())) {
            throw new IllegalStateException("the getMessages id list holds " + element.getName()
                    + ", getInputMessage returns " + getInputMessage.getReturnType().getName());
        }
        return getInputMessage.invoke(null, messageId);
    }

    // --------------------------------------------------------------------- plumbing

    /**
     * ConnectionsManager.sendRequest through the two-argument overload the built request fits.
     * Its first parameter is TLObject up to 13.2.2 and TLMethod&lt;?&gt; from 13.5.0 - the Phase
     * 162 trap shape - so the descriptor is read off the host, never written into the dex.
     */
    private static void send(int account, Object request, RequestDelegate callback) throws ReflectiveOperationException {
        Method sendRequest = sendRequestFor(request.getClass());
        if (sendRequest == null) {
            throw new NoSuchMethodException("ConnectionsManager.sendRequest(" + request.getClass().getName() + ", RequestDelegate)");
        }
        sendRequest.invoke(ConnectionsManager.getInstance(account), request, callback);
    }

    private static Method sendRequestFor(Class<?> request) {
        for (Method method : ConnectionsManager.class.getMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (method.getName().equals("sendRequest") && params.length == 2
                    && params[0].isAssignableFrom(request) && params[1] == RequestDelegate.class) {
                return method;
            }
        }
        return null;
    }

    private static Method updateUserInfoFor(Class<?> userFull) {
        for (Method method : MessagesStorage.class.getMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (method.getName().equals("updateUserInfo") && params.length == 2
                    && params[0].isAssignableFrom(userFull) && params[1] == boolean.class) {
                return method;
            }
        }
        return null;
    }

    /** A type the host keeps under one of two names: 13.5.0's tlgen one, else TLRPC's nested one. Loaded, never initialised here. */
    private static Class<?> tl(String nested, String tlgen) throws ClassNotFoundException {
        ClassLoader host = MessagesController.class.getClassLoader();
        try {
            return Class.forName("org.telegram.tlgen." + tlgen, false, host);
        } catch (ClassNotFoundException first) {
            return Class.forName("org.telegram.tgnet.TLRPC$" + nested, false, host);
        }
    }

    private static Field field(Object target, String name) throws NoSuchFieldException {
        return target.getClass().getField(name);
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        return owner.getField(name);
    }

    /** The element class of a list field's declared type, null when the dex carries no signature for it. */
    private static Class<?> elementType(Field list) {
        Type generic = list.getGenericType();
        if (generic instanceof ParameterizedType) {
            Type[] arguments = ((ParameterizedType) generic).getActualTypeArguments();
            if (arguments.length == 1 && arguments[0] instanceof Class) {
                return (Class<?>) arguments[0];
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ self-check

    /**
     * Every name this class looks up, resolved now without a live app: classes, methods,
     * fields and constructors only, no controller instance, nothing initialised. The answer is
     * the generation the host speaks and, when one fails, the first lookup that did. It cannot
     * throw. PlayerHook logs it at load, so a host that moved again shows up there instead of
     * at the first "Save to my profile", and the desktop check runs this same method on each
     * compile jar.
     */
    static String probe() {
        String step = "the Chat class";
        int ok = 0;
        String shape = "unknown";
        try {
            Class<?> chat = tl("Chat", "TLGen_Chat");
            boolean tlgen = chat.getName().startsWith("org.telegram.tlgen.");
            shape = tlgen ? "tlgen (13.5.0+)" : "legacy (13.2.2 and earlier)";
            ok++;
            step = "MessagesController.getChat";
            if (MessagesController.class.getMethod("getChat", Long.class).getReturnType() != chat) {
                throw new IllegalStateException("getChat does not return the Chat class");
            }
            ok++;
            step = "Chat.migrated_to.channel_id";
            if (field(chat, "migrated_to").getType().getField("channel_id").getType() != long.class) {
                throw new IllegalStateException("migrated_to.channel_id is not a long");
            }
            ok++;
            step = "account.saveMusic";
            Class<?> saveMusic = tl("TL_account_saveMusic", "TLMethod_account_saveMusic");
            saveMusic.getConstructor();
            step = "account.saveMusic fields";
            Class<?> inputDocument = field(saveMusic, "id").getType();
            Method getInputDocument = MessagesController.class.getMethod("getInputDocument", TLRPC.Document.class);
            if (field(saveMusic, "unsave").getType() != boolean.class || getInputDocument.getReturnType() != inputDocument) {
                throw new IllegalStateException("unsave / id do not match getInputDocument");
            }
            ok++;
            step = "MessagesController.getUserFull";
            Class<?> userFull = tl("UserFull", "TLGen_UserFull");
            if (!userFull.isAssignableFrom(MessagesController.class.getMethod("getUserFull", long.class).getReturnType())) {
                throw new IllegalStateException("getUserFull does not return a UserFull");
            }
            step = "UserFull.flags2 / saved_music";
            if (field(userFull, "flags2").getType() != int.class || field(userFull, "saved_music").getType() != TLRPC.Document.class) {
                throw new IllegalStateException("flags2 / saved_music changed type");
            }
            step = "MessagesStorage.updateUserInfo";
            if (updateUserInfoFor(userFull) == null) {
                throw new NoSuchMethodException("MessagesStorage.updateUserInfo(<UserFull>, boolean)");
            }
            ok++;
            step = "messages.getMessages";
            lookupGetMessages(tl("TL_messages_getMessages", "TLMethod_messages_getMessages"), false);
            ok++;
            step = "channels.getMessages";
            lookupGetMessages(tl("TL_channels_getMessages", "TLMethod_channels_getMessages"), true);
            ok++;
            step = "messages_Messages.messages";
            Class<?> messagesClass = tl("messages_Messages", "TLGen_messages_Messages");
            Class<?> element = elementType(field(messagesClass, "messages"));
            if (!Collection.class.isAssignableFrom(field(messagesClass, "messages").getType())
                    || (element != null && element != TLRPC.Message.class)) {
                throw new IllegalStateException("messages is not a list of Message");
            }
            ok++;
            step = "ConnectionsManager.sendRequest";
            if (sendRequestFor(saveMusic) == null) {
                throw new NoSuchMethodException("ConnectionsManager.sendRequest(<account.saveMusic>, RequestDelegate)");
            }
            ok++;
            return shape + ", " + ok + " lookups ok";
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            return shape + " - BROKEN at " + step + " (" + ok + " ok): " + e;
        }
    }

    private static void lookupGetMessages(Class<?> requestClass, boolean channel) throws ReflectiveOperationException {
        requestClass.getConstructor();
        Field id = field(requestClass, "id");
        Class<?> element = elementType(id);
        if (!Collection.class.isAssignableFrom(id.getType())) {
            throw new IllegalStateException("id is not a list");
        }
        Method getInputMessage;
        try {
            getInputMessage = MessagesController.class.getMethod("getInputMessage", int.class);
            if (element != null && element != Integer.class && !element.isAssignableFrom(getInputMessage.getReturnType())) {
                throw new IllegalStateException("id holds " + element.getName() + ", getInputMessage returns " + getInputMessage.getReturnType().getName());
            }
        } catch (NoSuchMethodException legacy) {
            if (element != null && element != Integer.class) {
                throw new IllegalStateException("id holds " + element.getName() + " and there is no getInputMessage");
            }
        }
        if (channel) {
            Class<?> inputChannel = field(requestClass, "channel").getType();
            Method getInputChannel = MessagesController.class.getMethod("getInputChannel", long.class);
            if (!inputChannel.isAssignableFrom(getInputChannel.getReturnType())) {
                throw new IllegalStateException("channel does not match getInputChannel");
            }
        }
    }
}
