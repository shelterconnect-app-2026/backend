package org.shelterconnect.api.importing;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;

class PublicShelterSyncTest {
    @Test void backupRehearsalAndSmokeBootWithDisabledAssetWorkersCannotFetchOrApplyTheDirectory() {
        var worker=mock(PublicShelterSync.class);
        new PublicShelterScheduler(worker,false,false).tick();new PublicShelterScheduler(worker,true,false).tick();
        new PublicShelterScheduler(worker,false,true).tick();verifyNoInteractions(worker);
        new PublicShelterScheduler(worker,true,true).tick();verify(worker).tick();
    }
    @Test void appliesOnlyACompleteSnapshotAndRecordsSanitizedFailureWithoutChangingShelters() {
        var store=mock(PublicShelterStore.class);var client=mock(PublicShelterClient.class);var sync=new PublicShelterSync(store,client);
        UUID token=UUID.randomUUID();when(client.configured()).thenReturn(true);when(store.claim()).thenReturn(token);
        when(client.fetchAll()).thenThrow(new PublicShelterClient.Unavailable("PUBLIC_SHELTER_HTTP_429"));
        sync.tick();verify(store).fail(token,"PUBLIC_SHELTER_HTTP_429");verify(store,never()).finish(any(),any());
        var snapshot=new PublicShelterClient.Snapshot(List.of(),0);doReturn(snapshot).when(client).fetchAll();sync.tick();
        verify(store).finish(token,snapshot);
    }
    @Test void noKeyOrLeaseDoesNotContactTheGovernmentApi() {
        var store=mock(PublicShelterStore.class);var client=mock(PublicShelterClient.class);var sync=new PublicShelterSync(store,client);
        sync.tick();verifyNoInteractions(store);verify(client,never()).fetchAll();
        when(client.configured()).thenReturn(true);sync.tick();verify(client,never()).fetchAll();
    }
}
