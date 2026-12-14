package com.example.smartrec.service.storage;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class StorageLocations {
    private final Map<String, ObjectStorage> stores = new HashMap<>();

    public StorageLocations(List<ObjectStorage> configuredStores) {
        for (ObjectStorage storage : configuredStores) {
            String alias = storage.location().alias();
            if (alias == null || !alias.matches("[a-zA-Z0-9_-]{1,64}") || stores.putIfAbsent(alias, storage) != null) {
                throw new IllegalArgumentException("Invalid or duplicate storage alias");
            }
        }
    }

    public ObjectStorage require(String alias) {
        ObjectStorage storage = alias == null ? null : stores.get(alias);
        if (storage == null) {
            throw new IllegalArgumentException("Storage alias is not configured");
        }
        return storage;
    }
}
