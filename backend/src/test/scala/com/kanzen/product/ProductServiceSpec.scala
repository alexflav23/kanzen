package com.kanzen.product

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

/** F35 / Issue #22 unit tests (FreeSpec): reorder triggers and stock-policy derivation. */
class ProductServiceSpec extends AnyFreeSpec with Matchers {
  "ProductService.needsReorder" - {
    "out -> reorder" in { ProductService.needsReorder("out") shouldBe true }
    "out_of_stock -> reorder" in { ProductService.needsReorder("out_of_stock") shouldBe true }
    "low -> reorder" in { ProductService.needsReorder("low") shouldBe true }
    "in_stock -> no reorder" in { ProductService.needsReorder("in_stock") shouldBe false }
  }

  "ProductService.deriveStockStatus" - {
    "explicit mark_out -> out_of_stock" in {
      ProductService.deriveStockStatus(BigDecimal(5), Some(BigDecimal(2)), "mark_out") shouldBe "out_of_stock"
    }
    "explicit mark_low -> low" in {
      ProductService.deriveStockStatus(BigDecimal(5), Some(BigDecimal(2)), "mark_low") shouldBe "low"
    }
    "zero resulting quantity -> out_of_stock" in {
      ProductService.deriveStockStatus(BigDecimal(0), Some(BigDecimal(2)), "consumption") shouldBe "out_of_stock"
    }
    "at or below minStockQty -> low" in {
      ProductService.deriveStockStatus(BigDecimal(2), Some(BigDecimal(2)), "consumption") shouldBe "low"
      ProductService.deriveStockStatus(BigDecimal(1), Some(BigDecimal(2)), "adjustment") shouldBe "low"
    }
    "above minStockQty -> in_stock" in {
      ProductService.deriveStockStatus(BigDecimal(6), Some(BigDecimal(2)), "restock") shouldBe "in_stock"
    }
  }
}
