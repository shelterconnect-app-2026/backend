package org.shelterconnect.api.management;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.mockito.Mockito.*;

class PublicAnimalSyncSchedulerTest {
    @Test void absentKeyDoesNotClaimOrHideAnyDog() {
        var client=mock(PublicAnimalClient.class);var store=mock(PublicAnimalSyncStore.class);
        new PublicAnimalSyncScheduler(client,store).tick();verifyNoInteractions(store);
    }
    @Test void unknownStatesAreErrorsAndDoNotBecomeProtectionOrMissing() {
        var client=mock(PublicAnimalClient.class);var store=mock(PublicAnimalSyncStore.class);
        var work=new PublicAnimalSyncStore.Work(UUID.randomUUID(),"442418202601187","342418201300001","20261015",UUID.randomUUID(),Instant.now());
        when(client.configured()).thenReturn(true);when(store.claim()).thenReturn(work);
        var record=new JsonMapper().createObjectNode().put("processState","unrecognized");
        when(client.lookup(work.animalId(),work.happenedOn())).thenReturn(record);
        new PublicAnimalSyncScheduler(client,store).tick();
        verify(store).finish(eq(work),eq(record),eq("PUBLIC_SOURCE_UNKNOWN_STATE"),any());
    }
    @Test void validEndedStateIsForwardedForAtomicHiding() {
        var client=mock(PublicAnimalClient.class);var store=mock(PublicAnimalSyncStore.class);
        var work=new PublicAnimalSyncStore.Work(UUID.randomUUID(),"442418202601187","342418201300001","20261015",UUID.randomUUID(),Instant.now());
        when(client.configured()).thenReturn(true);when(store.claim()).thenReturn(work);
        var record=new JsonMapper().createObjectNode().put("processState","종료(입양)");
        when(client.lookup(work.animalId(),work.happenedOn())).thenReturn(record);
        new PublicAnimalSyncScheduler(client,store).tick();verify(store).finish(eq(work),eq(record),isNull(),any());
    }
}
