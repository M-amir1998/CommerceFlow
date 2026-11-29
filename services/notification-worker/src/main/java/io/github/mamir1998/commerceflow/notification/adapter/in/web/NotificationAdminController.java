package io.github.mamir1998.commerceflow.notification.adapter.in.web;

import io.github.mamir1998.commerceflow.notification.application.NotificationService;
import io.github.mamir1998.commerceflow.notification.application.NotificationService.NotificationView;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only operator view of an order's notifications (role {@code operations-admin}; OIDC
 * enforcement arrives with the security step of milestone 9, until then loopback only).
 */
@RestController
@RequestMapping("/api/v1/admin/notifications")
class NotificationAdminController {

  private final NotificationService notifications;

  NotificationAdminController(NotificationService notifications) {
    this.notifications = notifications;
  }

  @GetMapping
  List<NotificationView> byOrder(@RequestParam UUID orderId) {
    return notifications.forOrder(orderId);
  }
}
