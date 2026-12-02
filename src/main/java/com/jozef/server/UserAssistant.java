package com.jozef.server;

import com.jozef.assistant.AssistantCapability;
import com.jozef.assistant.WeatherAction;
import com.jozef.configuration.JozefProperties;
import com.jozef.core.agent.AgentResult;
import com.jozef.core.agent.AgentRuntime;
import com.jozef.core.builtin.GetTimeAction;
import com.jozef.core.context.DefaultContextAggregator;
import com.jozef.core.events.Event;
import com.jozef.core.events.EventBus;
import com.jozef.core.events.EventListener;
import com.jozef.core.memory.FileLongTermMemory;
import com.jozef.core.memory.MemoryCapability;
import com.jozef.core.security.ConversationalConfirmationService;
import com.jozef.core.security.PermissionManager;
import com.jozef.core.session.Session;
import com.jozef.core.session.SessionManager;
import com.jozef.core.tool.ToolRegistry;
import com.jozef.google.GoogleCapability;
import com.jozef.google.auth.GoogleAuthService;
import com.jozef.llm.LLMProvider;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One user's Jozef: own conversation, memory, tools and Google access, kept in the user's own
 * directory. Nothing here can touch the computer the server runs on.
 */
final class UserAssistant {

    static final String CHANNEL = "app";
    private static final String SPOKEN_HINT = " Powiedz tak albo nie.";
    private static final String SIGN_IN_HINT = "Google is not connected (access expired or was removed). "
            + "Tell the user to tap 'Połącz Google' in the app menu and then repeat the request.";

    /** {@code confirmId} is set while {@code text} asks the user to approve an action. */
    record Reply(String text, String confirmId) {}

    private final SessionManager sessions;
    private final ToolRegistry tools = new ToolRegistry();
    private final AgentRuntime agent;
    private final GoogleAuthService google;
    private final ReentrantLock turn = new ReentrantLock();
    private volatile String confirmId;

    /** @param google the user's Google access, or {@code null} in the trial mode */
    UserAssistant(Path dir, UserStore.Profile profile, GoogleAuthService google, LLMProvider llm,
                  JozefProperties props, String weatherCity) {
        this.google = google;
        this.sessions = new SessionManager(dir.resolve("session.json").toString());
        FileLongTermMemory memory = new FileLongTermMemory(dir.resolve("memory.json").toString());

        tools.register(new GetTimeAction());
        tools.register(new WeatherAction(weatherCity));
        new MemoryCapability(memory, tools).initialize();
        GoogleCapability googleTools = google == null ? null : GoogleCapability.hosted(tools, google, SIGN_IN_HINT);
        new AssistantCapability(memory, googleTools, null, tools).initialize();

        this.agent = new AgentRuntime(llm, tools,
                new AppPromptProvider(profile::name, google != null, Clock.systemDefaultZone()),
                NO_EVENTS, sessions, new PermissionManager(), new ConversationalConfirmationService(),
                props.agent(), props.llm(),
                new DefaultContextAggregator(memory, props.memory().workingMemorySize()), props.memory());
    }

    /** Events feed the desktop UI and its log; on the server they would only log private text. */
    private static final EventBus NO_EVENTS = new EventBus() {
        @Override public <E extends Event> void register(Class<E> eventType, EventListener<E> listener) {}
        @Override public void publish(Event event) {}
    };

    GoogleAuthService google() {
        return google;
    }

    ToolRegistry tools() {
        return tools;
    }

    /** A previous message is still being answered. */
    static final class BusyException extends RuntimeException {}

    /** The question the user answered is no longer the open one. */
    static final class StaleConfirmationException extends RuntimeException {}

    /**
     * A typed or spoken message. {@code shownQuestionId} is the question visible on the sender's screen
     * (or {@code null}): a "tak" must never approve a question that another device opened meanwhile.
     */
    Reply say(String text, String shownQuestionId) {
        return exclusively(() -> {
            String open = currentConfirmId();
            if (open != null && !open.equals(shownQuestionId)) throw new StaleConfirmationException();
            return run(text);
        });
    }

    /** Answer given with the Tak/Nie buttons: counts only for the question it was shown under. */
    Reply answer(String questionId, boolean yes) {
        return exclusively(() -> {
            if (questionId == null || !questionId.equals(currentConfirmId())) throw new StaleConfirmationException();
            return run(yes ? "tak" : "nie");
        });
    }

    void startOver() {
        exclusively(() -> {
            if (agent.hasPendingConfirmation(CHANNEL)) agent.process("nie", CHANNEL); // drop the parked action
            confirmId = null;
            sessions.reset();
            return null;
        });
    }

    private Reply run(String text) {
        AgentResult result = agent.process(text, CHANNEL);
        confirmId = agent.hasPendingConfirmation(CHANNEL) ? UUID.randomUUID().toString() : null;
        String reply = result.text() == null || result.text().isBlank() ? "Gotowe." : forScreen(result.text());
        return new Reply(reply, confirmId);
    }

    private <T> T exclusively(java.util.function.Supplier<T> work) {
        if (!turn.tryLock()) throw new BusyException();
        try {
            return work.get();
        } finally {
            turn.unlock();
        }
    }

    boolean isBusy() {
        return turn.isLocked();
    }

    String currentConfirmId() {
        return agent.hasPendingConfirmation(CHANNEL) ? confirmId : null;
    }

    List<Session.ConversationTurn> history(int limit) {
        List<Session.ConversationTurn> all = sessions.current().conversation();
        return all.subList(Math.max(0, all.size() - limit), all.size()).stream()
                .map(t -> new Session.ConversationTurn(t.role(), forScreen(t.content()), t.timestamp()))
                .toList();
    }

    /** The app shows buttons instead of asking for a spoken yes/no. */
    private static String forScreen(String text) {
        return text.endsWith(SPOKEN_HINT) ? text.substring(0, text.length() - SPOKEN_HINT.length()) : text;
    }
}
