package org.shelterconnect.api.behavior;

import java.util.UUID;
import org.springframework.stereotype.Service;
import org.shelterconnect.api.chat.AiFailure;
import tools.jackson.databind.JsonNode;

/** Shared durable AI invocation; replay never submits an already-started request again. */
@Service
public class BehaviorSuggestionRunner {
    private final BehaviorSuggestionStore store;
    private final BehaviorSuggestionProvider provider;
    public BehaviorSuggestionRunner(BehaviorSuggestionStore store,BehaviorSuggestionProvider provider) {
        this.store=store;this.provider=provider;
    }
    public BehaviorSuggestionStore.Job suggest(UUID subject,UUID dog,JsonNode body) {
        var work=store.prepare(subject,dog,body);if(!work.execute())return work.job();
        try {return store.complete(subject,dog,work.job().id(),BehaviorTraitMapping.map(provider.suggest(work.observations()),work.observations()),work.observations());}
        catch(AiFailure ex) {store.fail(work.job().id(),ex.code());return store.read(subject,dog,work.job().id());}
        catch(BehaviorException ex) {store.fail(work.job().id(),ex.code);throw ex;}
        catch(RuntimeException ex) {store.fail(work.job().id(),"SUGGESTION_INTERRUPTED");throw ex;}
    }
}
