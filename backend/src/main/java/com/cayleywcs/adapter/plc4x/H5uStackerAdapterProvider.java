package com.cayleywcs.adapter.plc4x;

import com.cayleywcs.adapter.AdapterContext;
import com.cayleywcs.adapter.ApplicationAdapterCatalog;
import com.cayleywcs.adapter.ApplicationAdapterProvider;
import com.cayleywcs.adapter.ProtocolAdapter;
import org.springframework.stereotype.Component;

@Component
public class H5uStackerAdapterProvider implements ApplicationAdapterProvider {
    @Override public String adapterType() { return ApplicationAdapterCatalog.H5U_STACKER; }

    @Override public ProtocolAdapter create(AdapterContext context) {
        return new H5uStackerOpcUaAdapter();
    }
}
