package io.github.mamir1998.commerceflow.inventory.adapter.in.web;

import io.github.mamir1998.commerceflow.inventory.adapter.in.web.InventoryDtos.AdjustRequest;
import io.github.mamir1998.commerceflow.inventory.adapter.in.web.InventoryDtos.ReceiveRequest;
import io.github.mamir1998.commerceflow.inventory.adapter.in.web.InventoryDtos.StockResponse;
import io.github.mamir1998.commerceflow.inventory.application.InventoryService;
import io.github.mamir1998.commerceflow.inventory.domain.Sku;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Stock administration for the {@code inventory-admin} role (OIDC enforcement arrives in milestone
 * 9; until then the service binds to loopback). Every change writes an audited stock movement with
 * a mandatory reason. There is deliberately no endpoint to set stock or reserved values directly.
 */
@RestController
@RequestMapping("/api/v1/admin/inventory")
class StockAdminController {

  private final InventoryService inventory;

  StockAdminController(InventoryService inventory) {
    this.inventory = inventory;
  }

  @GetMapping("/{sku}")
  StockResponse get(@PathVariable String sku) {
    return StockResponse.from(inventory.getStock(Sku.of(sku)));
  }

  /** Goods received. Creates the stock record on first receipt. */
  @PostMapping("/{sku}/receipts")
  StockResponse receive(@PathVariable String sku, @Valid @RequestBody ReceiveRequest body) {
    return StockResponse.from(inventory.receive(Sku.of(sku), body.quantity(), body.reason()));
  }

  /** Correction after a count or damage. Cannot reduce on-hand below what is reserved. */
  @PostMapping("/{sku}/adjustments")
  StockResponse adjust(@PathVariable String sku, @Valid @RequestBody AdjustRequest body) {
    return StockResponse.from(inventory.adjust(Sku.of(sku), body.delta(), body.reason()));
  }
}
