package com.eda.connector;

import com.eda.exception.EdaException;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Registry of all active {@link DataSourceConnector} beans, keyed by {@code dataSourceId}. */
public class DataSourceConnectorRegistry {

    private final Map<String, DataSourceConnector> byId = new LinkedHashMap<>();

    public DataSourceConnectorRegistry(List<DataSourceConnector> connectors) {
        if (connectors != null) {
            for (DataSourceConnector c : connectors) {
                if (byId.put(c.dataSourceId(), c) != null) {
                    throw new IllegalStateException("duplicate dataSourceId: " + c.dataSourceId());
                }
            }
        }
    }

    public DataSourceConnector require(String dataSourceId) {
        DataSourceConnector c = byId.get(dataSourceId);
        if (c == null) {
            throw new EdaException(
                    "no connector registered for dataSourceId="
                            + dataSourceId
                            + " (available="
                            + byId.keySet()
                            + ")");
        }
        return c;
    }

    public Set<String> registeredIds() {
        return Collections.unmodifiableSet(byId.keySet());
    }

    public Collection<DataSourceConnector> all() {
        return Collections.unmodifiableCollection(byId.values());
    }
}
