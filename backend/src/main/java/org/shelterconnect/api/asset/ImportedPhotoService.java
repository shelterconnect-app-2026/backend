package org.shelterconnect.api.asset;

import java.util.*;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/** Importer uses exactly the upload validation, permission, hash and storage contract of staff uploads. */
@Service
public class ImportedPhotoService {
    private final PhotoUploadStore store;private final AssetStorage storage;
    public ImportedPhotoService(PhotoUploadStore store,AssetStorage storage) {this.store=store;this.storage=storage;}
    public UUID upload(UUID subject,UUID dog,JsonNode metadata,byte[] original) {
        byte[] png=PhotoUploadImage.normalize(original);
        var reservation=store.begin(subject,dog,metadata,AssetRigService.sha256(png));
        try {
            if(!reservation.completed())storage.putPhoto(dog,reservation.key(),png);
            return (UUID)store.complete(subject,reservation).get("photoId");
        } catch(RuntimeException failure) {store.release(reservation);throw failure;}
    }
}
