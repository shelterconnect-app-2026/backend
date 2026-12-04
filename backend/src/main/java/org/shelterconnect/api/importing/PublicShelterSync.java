package org.shelterconnect.api.importing;

import org.slf4j.*;
import org.springframework.stereotype.Service;

/** A full, validated directory commits atomically; a partial response never changes shelters. */
@Service
public class PublicShelterSync {
    private static final Logger log=LoggerFactory.getLogger(PublicShelterSync.class);
    private final PublicShelterStore store;private final PublicShelterClient client;
    public PublicShelterSync(PublicShelterStore store,PublicShelterClient client){this.store=store;this.client=client;}
    public void tick() {
        if(!client.configured())return;
        var token=store.claim();if(token==null)return;
        try {store.finish(token,client.fetchAll());}
        catch(RuntimeException failure) {
            String code=failure instanceof PublicShelterClient.Unavailable?failure.getMessage():"PUBLIC_SHELTER_APPLY_FAILED";
            if(code==null || !code.matches("PUBLIC_SHELTER_[A-Z0-9_]{1,48}"))code="PUBLIC_SHELTER_UNAVAILABLE";
            store.fail(token,code);log.warn("Public shelter refresh stopped; code={}",code);
        }
    }
}
