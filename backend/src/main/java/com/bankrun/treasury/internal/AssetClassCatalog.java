package com.bankrun.treasury.internal;

import com.bankrun.treasury.internal.persistence.AssetClassRepository;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** The asset classes, loaded once (lazily, thread-safe) and kept immutable in memory. */
@Component
public class AssetClassCatalog {

    private final AssetClassRepository repository;
    private volatile Map<String, AssetClass> classes;

    AssetClassCatalog(AssetClassRepository repository) {
        this.repository = repository;
    }

    public AssetClass get(String code) {
        AssetClass found = load().get(code);
        if (found == null) {
            throw new IllegalArgumentException("unknown asset class: " + code);
        }
        return found;
    }

    public Map<String, AssetClass> all() {
        return load();
    }

    private Map<String, AssetClass> load() {
        Map<String, AssetClass> local = classes;
        if (local == null) {
            synchronized (this) {
                local = classes;
                if (local == null) {
                    local = repository.findAll().stream()
                            .collect(Collectors.toUnmodifiableMap(AssetClass::code, c -> c));
                    classes = local;
                }
            }
        }
        return local;
    }
}
