package com.onebuild.triggerrule;

import org.springframework.data.jpa.repository.JpaRepository;

public interface WebhookDeliveryRepository extends JpaRepository<WebhookDelivery, Long> {

    boolean existsByProviderAndDeliveryId(String provider, String deliveryId);
}
