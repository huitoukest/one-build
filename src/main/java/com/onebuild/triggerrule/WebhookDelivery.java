package com.onebuild.triggerrule;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** Webhook 投递去重（provider + delivery_id 唯一）。 */
@Entity
@Table(name = "webhook_delivery")
@Getter
@Setter
@NoArgsConstructor
public class WebhookDelivery {

    @Id
    private Long id;
    private String provider;
    private String deliveryId;
    private LocalDateTime receivedAt;
}
