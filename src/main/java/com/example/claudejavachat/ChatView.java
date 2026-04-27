package com.example.claudejavachat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.dependency.CssImport;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H1;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.NativeLabel;
import com.vaadin.flow.component.html.Pre;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.notification.NotificationVariant;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.Scroller;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.server.VaadinSession;
import com.vaadin.flow.spring.annotation.SpringComponent;
import com.vaadin.flow.spring.annotation.UIScope;
import org.springaicommunity.claude.agent.sdk.ClaudeAsyncClient;
import org.springaicommunity.claude.agent.sdk.ClaudeClient;
import org.springaicommunity.claude.agent.sdk.config.PermissionMode;
import org.springaicommunity.claude.agent.sdk.permission.PermissionResult;
import org.springaicommunity.claude.agent.sdk.types.AssistantMessage;
import org.springaicommunity.claude.agent.sdk.types.Message;
import org.springaicommunity.claude.agent.sdk.types.ResultMessage;
import org.springaicommunity.claude.agent.sdk.types.ToolUseBlock;
import org.vaadin.firitin.components.messagelist.MarkdownMessage;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@SpringComponent
@UIScope
@Route("")
@PageTitle("Claude Java Chat")
@CssImport("./styles/app.css")
public class ChatView extends HorizontalLayout {

    private static final List<String> TOOL_SET = List.of("Read", "Write", "Edit", "LS", "Glob");

    private static final String DEFAULT_MODEL = "claude-sonnet-4-5-20250929";

    private static final String DEFAULT_SYSTEM_PROMPT = """
            You are a helpful assistant running in a web chat application.
            When users ask you to create, read, list, or edit files, operate only inside the current working directory.
            Do not use Bash. Use Read, Write, Edit, LS, and Glob for file operations.
            Ask for clarification only when the requested filename or operation is ambiguous.
            """;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private final ComboBox<ModelOption> modelSelect = new ComboBox<>("Model");

    private final TextArea systemPrompt = new TextArea("System prompt");

    private final Span workspaceLabel = new Span();

    private final Span costLabel = new Span("$0.000000");

    private final Span statusLabel = new Span("Not connected");

    private final VerticalLayout permissionList = new VerticalLayout();

    private final VerticalLayout messageList = new VerticalLayout();

    private final TextArea inputArea = new TextArea();

    private final Button sendButton = new Button("Send", new Icon(VaadinIcon.PAPERPLANE));

    private final Button newChatButton = new Button("New chat", new Icon(VaadinIcon.REFRESH));

    private ClaudeAsyncClient client;

    private Disposable currentStream;

    private MarkdownMessage currentAssistantMessage;

    private Path workspace;

    private boolean waiting;

    private double totalCost;

    public ChatView() {
        setSizeFull();
        setPadding(false);
        setSpacing(false);
        addClassName("app-shell");
        add(createSidebar(), createMainPanel());
        setFlexGrow(0, getComponentAt(0));
        setFlexGrow(1, getComponentAt(1));
    }

    @Override
    protected void onAttach(AttachEvent attachEvent) {
        this.workspace = createWorkspace();
        workspaceLabel.setText(workspace.toString());
        addWelcomeMessage();
    }

    @Override
    protected void onDetach(DetachEvent detachEvent) {
        closeClient();
        if (currentStream != null && !currentStream.isDisposed()) {
            currentStream.dispose();
        }
    }

    private VerticalLayout createSidebar() {
        H1 title = new H1("Claude Java Chat");
        title.addClassName("sidebar-title");

        modelSelect.setItems(new ModelOption("Sonnet 4.5", "claude-sonnet-4-5-20250929"),
                new ModelOption("Opus 4.5", "claude-opus-4-5-20251101"),
                new ModelOption("Haiku 4.5", "claude-haiku-4-5-20251001"));
        modelSelect.setItemLabelGenerator(ModelOption::label);
        modelSelect.setValue(new ModelOption("Sonnet 4.5", DEFAULT_MODEL));
        modelSelect.setWidthFull();

        systemPrompt.setValue(DEFAULT_SYSTEM_PROMPT);
        systemPrompt.setWidthFull();
        systemPrompt.setMinHeight("220px");
        systemPrompt.setHelperText("Applied when a new chat starts.");

        newChatButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        newChatButton.setWidthFull();
        newChatButton.addClickListener(event -> resetConversation());

        VerticalLayout workspaceBox = labeledValue("Workspace", workspaceLabel);
        VerticalLayout costBox = labeledValue("Cost", costLabel);
        VerticalLayout statusBox = labeledValue("Status", statusLabel);

        VerticalLayout sidebar = new VerticalLayout(title, modelSelect, systemPrompt, newChatButton, workspaceBox, costBox,
                statusBox);
        sidebar.addClassName("sidebar");
        sidebar.setWidth("340px");
        sidebar.setHeightFull();
        sidebar.setPadding(true);
        sidebar.setSpacing(true);
        return sidebar;
    }

    private VerticalLayout createMainPanel() {
        H2 heading = new H2("Workspace Agent");
        heading.addClassName("chat-title");
        Span subtitle = new Span("Ask questions or create files in the session workspace.");
        subtitle.addClassName("chat-subtitle");

        VerticalLayout header = new VerticalLayout(heading, subtitle);
        header.addClassName("chat-header");
        header.setPadding(false);
        header.setSpacing(false);

        permissionList.addClassName("permission-list");
        permissionList.setPadding(false);
        permissionList.setSpacing(true);
        permissionList.setVisible(false);

        messageList.setWidthFull();
        messageList.setPadding(true);
        messageList.setSpacing(true);
        messageList.addClassName("message-list");

        Scroller scroller = new Scroller(messageList);
        scroller.setSizeFull();
        scroller.setScrollDirection(Scroller.ScrollDirection.VERTICAL);

        inputArea.setPlaceholder("Type a message... Shift+Enter for a new line");
        inputArea.setWidthFull();
        inputArea.setMinHeight("72px");
        inputArea.setMaxHeight("160px");

        sendButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        sendButton.addClickListener(event -> sendMessage());

        HorizontalLayout inputBar = new HorizontalLayout(inputArea, sendButton);
        inputBar.addClassName("input-bar");
        inputBar.setWidthFull();
        inputBar.setPadding(true);
        inputBar.setSpacing(true);
        inputBar.setAlignItems(FlexComponent.Alignment.END);
        inputBar.expand(inputArea);

        VerticalLayout main = new VerticalLayout(header, permissionList, scroller, inputBar);
        main.addClassName("main-panel");
        main.setSizeFull();
        main.setPadding(false);
        main.setSpacing(false);
        main.setFlexGrow(1, scroller);
        return main;
    }

    private VerticalLayout labeledValue(String label, Span value) {
        NativeLabel nativeLabel = new NativeLabel(label);
        nativeLabel.addClassName("metric-label");
        value.addClassName("metric-value");
        VerticalLayout layout = new VerticalLayout(nativeLabel, value);
        layout.addClassName("metric-box");
        layout.setPadding(false);
        layout.setSpacing(false);
        return layout;
    }

    private void sendMessage() {
        String prompt = inputArea.getValue() == null ? "" : inputArea.getValue().trim();
        if (prompt.isEmpty() || waiting) {
            return;
        }

        UI ui = UI.getCurrent();
        ensureClient(ui);

        inputArea.clear();
        setWaiting(true, "Waiting for Claude...");
        addUserMessage(prompt);
        currentAssistantMessage = addAssistantMessage("_Thinking..._");
        scrollToBottom();

        Flux<Message> messages = client.isConnected() ? client.query(prompt).messages() : client.connect(prompt).messages();
        currentStream = messages
                .doOnSubscribe(subscription -> ui.access(() -> setStatus("Connected")))
                .doOnError(error -> ui.access(() -> showError(error)))
                .doFinally(signal -> ui.access(this::finishTurn))
                .subscribe(message -> ui.access(() -> handleMessage(message)));
    }

    private void ensureClient(UI ui) {
        if (client != null) {
            return;
        }

        String selectedModel = Objects.requireNonNullElse(modelSelect.getValue(), new ModelOption("Sonnet 4.5", DEFAULT_MODEL)).id();
        client = ClaudeClient.async()
                .workingDirectory(workspace)
                .model(selectedModel)
                .systemPrompt(systemPrompt.getValue())
                .tools(TOOL_SET)
                .permissionMode(PermissionMode.DEFAULT)
                .timeout(Duration.ofMinutes(10))
                .build();
        client.setToolPermissionCallback((toolName, input, context) -> requestPermission(ui, toolName, input));
        statusLabel.setText("Connected");
    }

    private PermissionResult requestPermission(UI ui, String toolName, Map<String, Object> input) {
        CompletableFuture<PermissionResult> decision = new CompletableFuture<>();
        ui.access(() -> addPermissionCard(toolName, input, decision));
        try {
            return decision.get(5, TimeUnit.MINUTES);
        }
        catch (TimeoutException e) {
            return PermissionResult.deny("Permission request timed out in the web UI.");
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return PermissionResult.deny("Permission request was interrupted.");
        }
        catch (Exception e) {
            return PermissionResult.deny("Permission request failed: " + e.getMessage());
        }
    }

    private void addPermissionCard(String toolName, Map<String, Object> input, CompletableFuture<PermissionResult> decision) {
        permissionList.setVisible(true);

        Div card = new Div();
        card.addClassName("permission-card");

        Span title = new Span("Claude wants to use " + toolName);
        title.addClassName("permission-title");

        Pre payload = new Pre(toJson(input));
        payload.addClassName("permission-payload");

        Button allow = new Button("Allow", new Icon(VaadinIcon.CHECK));
        allow.addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SUCCESS);
        Button deny = new Button("Deny", new Icon(VaadinIcon.CLOSE));
        deny.addThemeVariants(ButtonVariant.LUMO_ERROR);

        allow.addClickListener(event -> resolvePermission(card, decision, PermissionResult.allow(), "Permission allowed."));
        deny.addClickListener(event -> resolvePermission(card, decision,
                PermissionResult.deny("Denied by user in the web UI."), "Permission denied."));

        HorizontalLayout actions = new HorizontalLayout(allow, deny);
        actions.setSpacing(true);
        card.add(title, payload, actions);
        permissionList.add(card);
    }

    private void resolvePermission(Div card, CompletableFuture<PermissionResult> decision, PermissionResult result,
            String status) {
        if (!decision.isDone()) {
            decision.complete(result);
        }
        permissionList.remove(card);
        permissionList.setVisible(permissionList.getComponentCount() > 0);
        setStatus(status);
    }

    private void handleMessage(Message message) {
        if (message instanceof AssistantMessage assistant) {
            if (assistant.hasToolUse()) {
                for (ToolUseBlock toolUse : assistant.getToolUses()) {
                    appendAssistant("\n\n_Using tool: " + toolUse.name() + "..._\n\n");
                }
            }
            String text = assistant.text();
            if (!text.isBlank()) {
                replaceThinkingIfNeeded();
                appendAssistant(text);
            }
        }
        else if (message instanceof ResultMessage result) {
            if (result.totalCostUsd() != null) {
                totalCost += result.totalCostUsd();
                costLabel.setText(String.format("$%.6f", totalCost));
            }
            if (result.isError()) {
                appendAssistant("\n\n**Claude reported an error.** " + safe(result.result()));
            }
        }
        scrollToBottom();
    }

    private void finishTurn() {
        if (currentAssistantMessage != null && currentAssistantMessage.getElement().getText().isBlank()) {
            currentAssistantMessage.appendMarkdown("_No text response was returned._");
        }
        currentAssistantMessage = null;
        setWaiting(false, "Ready");
        inputArea.focus();
    }

    private void showError(Throwable error) {
        replaceThinkingIfNeeded();
        appendAssistant("\n\n**Error:** " + safe(error.getMessage()));
        Notification notification = new Notification("Claude error: " + error.getMessage(), 6000,
                Notification.Position.TOP_CENTER);
        notification.addThemeVariants(NotificationVariant.LUMO_ERROR);
        notification.open();
        closeClient();
    }

    private void resetConversation() {
        closeClient();
        if (currentStream != null && !currentStream.isDisposed()) {
            currentStream.dispose();
        }
        permissionList.removeAll();
        permissionList.setVisible(false);
        messageList.removeAll();
        totalCost = 0;
        costLabel.setText("$0.000000");
        setWaiting(false, "Not connected");
        addWelcomeMessage();
        inputArea.focus();
    }

    private void closeClient() {
        if (client != null) {
            client.close().subscribe();
            client = null;
        }
    }

    private void addWelcomeMessage() {
        addAssistantMessage("""
                I can answer questions and work with files in this session workspace.

                Try: `please create a simple txt file in current folder`
                """);
    }

    private void addUserMessage(String prompt) {
        MarkdownMessage userMessage = new MarkdownMessage(prompt, "USER", LocalDateTime.now());
        userMessage.setAvatarColor(MarkdownMessage.Color.AVATAR_PRESETS[0]);
        userMessage.addClassName("user-message");
        messageList.add(userMessage);
    }

    private MarkdownMessage addAssistantMessage(String markdown) {
        MarkdownMessage message = new MarkdownMessage(markdown, "ASSISTANT", LocalDateTime.now());
        message.setAvatarColor(MarkdownMessage.Color.AVATAR_PRESETS[1]);
        message.addClassName("assistant-message");
        messageList.add(message);
        return message;
    }

    private void appendAssistant(String markdown) {
        if (currentAssistantMessage == null) {
            currentAssistantMessage = addAssistantMessage("");
        }
        currentAssistantMessage.appendMarkdown(markdown);
    }

    private void replaceThinkingIfNeeded() {
        if (currentAssistantMessage != null && currentAssistantMessage.getElement().getText().contains("Thinking")) {
            messageList.remove(currentAssistantMessage);
            currentAssistantMessage = addAssistantMessage("");
        }
    }

    private void setWaiting(boolean waiting, String status) {
        this.waiting = waiting;
        inputArea.setEnabled(!waiting);
        sendButton.setEnabled(!waiting);
        sendButton.setText(waiting ? "Working..." : "Send");
        sendButton.setIcon(new Icon(waiting ? VaadinIcon.SPINNER : VaadinIcon.PAPERPLANE));
        setStatus(status);
    }

    private void setStatus(String status) {
        statusLabel.setText(status);
    }

    private void scrollToBottom() {
        if (messageList.getComponentCount() > 0) {
            messageList.getComponentAt(messageList.getComponentCount() - 1).scrollIntoView();
        }
    }

    private Path createWorkspace() {
        String sessionId = VaadinSession.getCurrent() != null ? VaadinSession.getCurrent().getSession().getId() : UUID.randomUUID().toString();
        Path path = Path.of(System.getProperty("user.dir"), "workspaces", sessionId);
        try {
            Files.createDirectories(path);
            return path.toAbsolutePath().normalize();
        }
        catch (Exception e) {
            throw new IllegalStateException("Failed to create workspace: " + path, e);
        }
    }

    private String toJson(Map<String, Object> input) {
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(input);
        }
        catch (JsonProcessingException e) {
            return String.valueOf(input);
        }
    }

    private String safe(String value) {
        return value == null ? "" : value.replace("<", "&lt;").replace(">", "&gt;");
    }

    private record ModelOption(String label, String id) {
    }
}
