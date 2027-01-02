# Sessions

`piji-session` is for conversations that go on for a long time: a chat that must survive a restart, or one that
grows past the model's context window. It needs `piji-agent` and nothing else, so your application decides where
the conversations are stored. It is available from 0.4.0.

[`examples/chat-agent`](../examples/chat-agent) is a complete program that uses everything on this page.

## An agent that keeps its conversation

```java
Session session = Session.open(store, "chat-42");

SessionAgent agent = SessionAgent.create(SessionAgentOptions.builder(
        AgentOptions.builder(model).systemPrompt("You answer customers of a shop.").tools(tools).build(),
        session).build());

agent.subscribe(event -> { /* stream to the user */ });
agent.prompt("Where is my order?").join();
```

`Session.open` reads an existing conversation or starts a new one. `SessionAgent` records every message as soon as
it is finished, so a later `SessionAgent` with the same id, in any process, goes on from there. It also:

- summarizes the older part of the conversation when it nears the model's context window, and when a request is
  rejected as too long; `compact` does it on demand;
- sends the system prompt once, and later only what changed in it;
- tells the model about tools that were added or removed since the last run.

`prompt` runs one at a time. Create an agent per conversation when a message arrives, or keep it while the
conversation is active.

## Storing sessions

Implement `SessionStore` on your database. It only reads a session and appends to it; nothing is ever changed:

```java
public interface SessionStore {
    List<SessionEntry> load(String sessionId);
    void append(String sessionId, int position, List<SessionEntry> entries);
}
```

`SessionEntryCodec` turns an entry into one line of JSON and back, so a table can be as simple as:

```sql
create table chat_entry (
    session_id varchar(64) not null,
    position   int         not null,
    body       text        not null,
    primary key (session_id, position)
);
```

`position` is how many entries the writer believes the session has. `append` must write all the entries or none, in
one transaction, and throw `SessionException` if the session has a different number of entries. That happens when
two requests continue the same conversation at once: the second one fails instead of mixing into the first. Open the
session again to go on, or let only one request per conversation through. In the table above, number the new rows
from `position`: the primary key then rejects a writer that is behind.

When a write fails, the run ends with an error, and the agent's context goes back to what the store holds. Check
`agent.state().errorMessage()` after a run as well as the future.

The owner, title and deletion of a conversation are up to your own tables. Check that a user owns the session id
before you open it. `InMemorySessionStore` is for tests.

## The system prompt

A prompt that changes between messages is best given in sections:

```java
SessionAgentOptions.builder(agentOptions, session)
        .prompt(model -> {
            var sections = new LinkedHashMap<String, String>();
            sections.put("role", "You answer customers of a shop.");
            sections.put("today", "<today>" + LocalDate.now() + "</today>");
            return sections;
        })
```

The session asks for them before every prompt and sends only those that changed, which keeps the provider's prompt
cache valid. Wrap a section that can change in a tag of its name, so the model knows what an update replaces.

## Your own messages

`addMessage` puts something in the conversation that the user did not type, without starting a run. During a run it
waits until the run ends, so it cannot come between a tool call and its result:

```java
agent.addMessage(new CustomMessage("staff", List.of(new TextContent("A refund was approved.")), true, null,
        Instant.now()));
```

The model sees a `CustomMessage` as a user message. For a type of your own, implement `ContextMessage`, or
`AppMessage` if the model should not see it, and add an `AppMessageCodec` for it to the codec of your store with
`SessionEntryCodec.DEFAULT.withMessages(...)`.

## Compaction

`CompactionSettings` says when to summarize and how much of the recent conversation to keep. The default prompts
suit an agent that works on a task. For a chat, write your own with `CompactionPrompts`. `CompactionDetails` adds
facts to the summary that should not depend on the model, such as the orders that were looked up:

```java
SessionAgentOptions.builder(agentOptions, session)
        .compaction(new CompactionSettings(true, 16_384, 20_000))
        .compactionPrompts(prompts)
        .compactionDetails(details)
```

The original messages stay in the session, so you can still show the whole conversation to the user.

To use only the compaction, with messages you store yourself:

```java
if (settings.shouldCompact(ContextTokens.contextSize(messages), model.contextWindow())) {
    Optional<CompactionPlan> plan = CompactionPlan.of(messages, settings.keepRecentTokens());
    if (plan.isPresent()) {
        var summary = new Summarizer(ai, model, streamOptions).summarize(plan.get(), null);
        messages = plan.get().apply(messages, summary.text(), Instant.now());
    }
}
```

Give the agent `SessionMessage::convertToLlm` as its `convertToLlm`, or the model does not see the summary.
