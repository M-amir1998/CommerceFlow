package io.github.mamir1998.commerceflow.notification;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Notification worker: records terminal order outcomes and delivers them to a fake sink. */
@SpringBootApplication
public class NotificationWorkerApplication {

  public static void main(String[] args) {
    SpringApplication.run(NotificationWorkerApplication.class, args);
  }
}
