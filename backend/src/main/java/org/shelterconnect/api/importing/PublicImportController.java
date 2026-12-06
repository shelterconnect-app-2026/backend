package org.shelterconnect.api.importing;

import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import org.shelterconnect.api.auth.AccountService;
import org.shelterconnect.api.catalog.CatalogResponses.Item;
import tools.jackson.databind.JsonNode;

/** Operational status contains machine codes, never upstream URLs, source photos or credentials. */
@RestController
public class PublicImportController {
    private final AccountService accounts;private final PublicImportStore store;private final boolean switchEnabled;
    public PublicImportController(AccountService accounts,PublicImportStore store,@Value("${app.public-import.enabled:false}") boolean switchEnabled) {
        this.accounts=accounts;this.store=store;this.switchEnabled=switchEnabled;
    }
    @GetMapping("/v1/operations/public-import")
    public Item<Map<String,Object>> status(@AuthenticationPrincipal Jwt jwt) {
        if(!"OPERATOR".equals(accounts.profile(UUID.fromString(jwt.getSubject())).role()))throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return new Item<>(Map.of("switchEnabled",switchEnabled,"publicationMode","GENERATION_COMPLETE","discoveryScope","RECENT_THREE_MONTHS_PROTECTED",
            "lookbackMonths",3,"generationOrder","NEWEST_RESCUE_FIRST","discoveryOrder","NATIONAL_RESCUE_DATE_DESC","approvalRequired",false,"queue",store.status()));
    }
}
