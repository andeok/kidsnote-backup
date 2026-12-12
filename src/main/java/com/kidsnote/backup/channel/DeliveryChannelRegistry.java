package com.kidsnote.backup.channel;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.kidsnote.backup.domain.ChannelType;

/**
 * Holds every Spring-injected {@link DeliveryChannelHandler} keyed by
 * {@link ChannelType}. Duplicate registrations fail fast at startup; unknown
 * channel types raise a safe {@link DeliveryException}.
 */
@Component
public class DeliveryChannelRegistry {

    private final Map<ChannelType, DeliveryChannelHandler> handlers;

    public DeliveryChannelRegistry(List<DeliveryChannelHandler> handlerList) {
        Map<ChannelType, DeliveryChannelHandler> map = new EnumMap<>(ChannelType.class);
        for (DeliveryChannelHandler handler : handlerList) {
            DeliveryChannelHandler previous = map.putIfAbsent(handler.channelType(), handler);
            if (previous != null) {
                throw new IllegalStateException(
                        "Duplicate DeliveryChannelHandler registered for channel type " + handler.channelType());
            }
        }
        this.handlers = Collections.unmodifiableMap(map);
    }

    public boolean supports(ChannelType channelType) {
        return handlers.containsKey(channelType);
    }

    public DeliveryChannelHandler getHandler(ChannelType channelType) {
        DeliveryChannelHandler handler = handlers.get(channelType);
        if (handler == null) {
            throw new DeliveryException(ErrorCategory.RETRYABLE,
                    "Unsupported delivery channel type: " + channelType);
        }
        return handler;
    }
}
