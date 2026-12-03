package org.shelterconnect.api.behavior;

import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.shelterconnect.api.catalog.CatalogResponses.Item;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/v1/shelter-admin/dogs/{dogId}/behavior/suggestions")
public class BehaviorSuggestionController {
    private final BehaviorSuggestionStore store;private final BehaviorSuggestionRunner runner;
    public BehaviorSuggestionController(BehaviorSuggestionStore store,BehaviorSuggestionRunner runner) { this.store=store;this.runner=runner; }
    @PostMapping
    public Item<BehaviorSuggestionStore.Job> suggest(@AuthenticationPrincipal Jwt jwt,@PathVariable String dogId,@RequestBody JsonNode body) {
        return new Item<>(runner.suggest(UUID.fromString(jwt.getSubject()),BehaviorInput.id(dogId),body));
    }

    @GetMapping("/{suggestionId}")
    public Item<BehaviorSuggestionStore.Job> read(@AuthenticationPrincipal Jwt jwt,@PathVariable String dogId,@PathVariable String suggestionId) {
        return new Item<>(store.read(UUID.fromString(jwt.getSubject()),BehaviorInput.id(dogId),BehaviorInput.id(suggestionId)));
    }
}
