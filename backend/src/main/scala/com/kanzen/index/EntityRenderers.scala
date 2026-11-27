package com.kanzen.index

import cats.effect.IO
import cats.syntax.all._
import com.kanzen.s3.ObjectStore
import doobie._
import doobie.implicits._
import doobie.postgres.implicits._
import doobie.postgres.circe.jsonb.implicits._
import doobie.util.transactor.Transactor
import io.circe.Json

import java.time.LocalDate
import java.util.UUID

object PersonDocRenderer {
  private final case class P(
      tenantId: UUID,
      name: String,
      role: Option[String],
      jurisdiction: Option[String],
      owner: Option[UUID],
      propertyId: Option[UUID],
      prop: Option[String],
      contractType: Option[String],
      startDate: Option[LocalDate],
      endDate: Option[LocalDate],
      permitNo: Option[String],
      permitExpiry: Option[LocalDate],
      reviewDue: Option[LocalDate],
      payrollRef: Option[String],
      notes: Option[String],
      emergency: Json
  )

  private def row(id: UUID): ConnectionIO[Option[P]] =
    sql"""select e.tenant_id, e.name, e.role, e.jurisdiction, e.owner_id, e.property_id, p.name,
                 e.contract_type, e.start_date, e.end_date, e.work_permit_no, e.permit_expiry,
                 e.review_due, e.payroll_ref, e.notes, e.emergency_contacts
          from employment_records e left join properties p on p.id = e.property_id and p.tenant_id = e.tenant_id
          where e.id = $id and e.deleted_at is null""".query[P].option

  private def contactNames(j: Json): String =
    j.asArray.map(_.flatMap(_.hcursor.get[String]("name").toOption).mkString(", ")).getOrElse("")

  def render(id: UUID): ConnectionIO[Option[RenderedDoc]] = row(id).map(_.map { p =>
    val facts = List(
      Some(p.name),
      p.role.map(r => s"role $r"),
      p.prop.map(x => s"based at $x"),
      p.jurisdiction.map(j => s"jurisdiction $j"),
      p.contractType.map(c => s"$c contract"),
      p.startDate.map(d => s"started $d"),
      p.endDate.map(d => s"ends $d"),
      p.permitNo.map(n => s"work permit $n"),
      p.permitExpiry.map(d => s"permit expires $d"),
      p.reviewDue.map(d => s"review due $d"),
      p.payrollRef.map(r => s"payroll ref $r"),
      Option(contactNames(p.emergency)).filter(_.nonEmpty).map(n => s"emergency contacts: $n"),
      p.notes
    ).flatten.mkString(". ")
    RenderedDoc("person", id, p.owner, p.propertyId, "household", p.name, facts, p.tenantId)
  })

  def allIds: ConnectionIO[List[UUID]] =
    sql"select id from employment_records where deleted_at is null".query[UUID].to[List]
}

object PropertyDocRenderer {
  private final case class Pr(
      tenantId: UUID,
      name: String,
      typ: Option[String],
      address: Option[String],
      jurisdiction: Option[String],
      ownership: Option[String],
      status: String,
      ccy: String,
      owner: Option[UUID]
  )

  private def row(id: UUID): ConnectionIO[Option[Pr]] =
    sql"""select tenant_id, name, type, address, jurisdiction, ownership, status, default_currency, owner_id
          from properties where id = $id and deleted_at is null""".query[Pr].option

  private def locations(id: UUID, tenantId: UUID): ConnectionIO[List[String]] =
    sql"select name from locations where property_id = $id and tenant_id = $tenantId and deleted_at is null order by sort_order limit 40"
      .query[String]
      .to[List]

  private def openDefects(id: UUID, tenantId: UUID): ConnectionIO[List[String]] =
    sql"""select title from defects where property_id = $id and tenant_id = $tenantId and status in ('open', 'in_progress')
          order by created_at desc limit 12""".query[String].to[List]

  def render(id: UUID): ConnectionIO[Option[RenderedDoc]] =
    row(id).flatMap {
      case None => Option.empty[RenderedDoc].pure[ConnectionIO]
      case Some(p) =>
        (locations(id, p.tenantId), openDefects(id, p.tenantId)).mapN { (locs, defs) =>
          val facts = List(
            Some(p.name),
            p.typ.map(t => s"type $t"),
            p.address.map(a => s"at $a"),
            p.jurisdiction.map(j => s"jurisdiction $j"),
            p.ownership.map(o => s"ownership $o"),
            Some(s"status ${p.status}"),
            Some(s"base currency ${p.ccy}")
          ).flatten.mkString(". ")
          val rooms = if (locs.isEmpty) "" else s" Locations: ${locs.mkString(", ")}."
          val issues = if (defs.isEmpty) "" else s" Open issues: ${defs.mkString("; ")}."
          Some(RenderedDoc("property", id, p.owner, Some(id), "household", p.name, facts + rooms + issues, p.tenantId))
        }
    }

  def allIds: ConnectionIO[List[UUID]] =
    sql"select id from properties where deleted_at is null".query[UUID].to[List]
}

/** Issue #17 — Renders document metadata, extracted body text (plain text, HTML/markdown, PDF streams), and OCR-derived
  * receipt/line-item text while preserving `sourceDocumentId = Some(documents.id)` and `visibility`.
  */
object DocumentDocRenderer {
  final case class D(
      tenantId: UUID,
      name: String,
      category: String,
      contentType: Option[String],
      s3Key: Option[String],
      immutable: Boolean,
      visibility: String,
      owner: Option[UUID],
      propertyId: Option[UUID],
      prop: Option[String],
      extractedText: Option[String]
  )

  private def row(id: UUID): ConnectionIO[Option[D]] =
    sql"""select d.tenant_id, d.name, d.category, d.content_type, d.s3_key, d.immutable, d.visibility,
                 d.owner_id, d.property_id, p.name, d.extracted_text
          from documents d left join properties p on p.id = d.property_id and p.tenant_id = d.tenant_id
          where d.id = $id and d.deleted_at is null""".query[D].option

  private def links(id: UUID, tenantId: UUID): ConnectionIO[List[(String, Option[String])]] =
    sql"select target_type, role from document_links where document_id = $id and tenant_id = $tenantId limit 20"
      .query[(String, Option[String])]
      .to[List]

  private def linkedReceiptOcr(docId: UUID, tenantId: UUID): ConnectionIO[List[String]] =
    sql"""select coalesce(r.merchant, '') || ' ' || coalesce(r.ocr_text, '') || ' ' ||
                 coalesce(string_agg(coalesce(li.description, '') || ' ' || coalesce(li.brand_norm, ''), '; '), '')
          from receipts r
          left join receipt_line_items li on li.receipt_id = r.id and li.tenant_id = r.tenant_id
          where r.document_id = $docId and r.tenant_id = $tenantId
          group by r.id, r.merchant, r.ocr_text"""
      .query[String]
      .to[List]

  def cacheExtractedText(id: UUID, tenantId: UUID, text: String): ConnectionIO[Int] =
    sql"update documents set extracted_text = $text where id = $id and tenant_id = $tenantId".update.run

  private def buildRendered(
      id: UUID,
      d: D,
      ls: List[(String, Option[String])],
      ocrSnippets: List[String],
      bodyOverride: Option[String]
  ): RenderedDoc = {
    val facts = List(
      Some(s"Document ${d.name}"),
      Some(s"category ${d.category}"),
      d.contentType.map(c => s"type $c"),
      d.prop.map(x => s"filed under $x"),
      if (d.immutable) Some("immutable original") else None
    ).flatten.mkString(". ")
    val attached =
      if (ls.isEmpty) ""
      else
        s" Attached to: ${ls.map { case (t, role) => role.map(rr => s"$t ($rr)").getOrElse(t) }.mkString(", ")}."
    val bodyContent = bodyOverride.orElse(d.extractedText).map(_.trim).filter(_.nonEmpty).fold("")(t => s" Content: $t")
    val ocrContent =
      ocrSnippets.map(_.trim).filter(_.nonEmpty) match {
        case Nil => ""
        case xs => s" OCR text: ${xs.mkString(" | ")}"
      }
    RenderedDoc(
      entityType = "document",
      entityId = id,
      owner = d.owner,
      property = d.propertyId,
      visibility = d.visibility,
      title = d.name,
      body = facts + attached + bodyContent + ocrContent,
      tenantId = d.tenantId,
      sourceDocumentId = Some(id)
    )
  }

  def render(id: UUID): ConnectionIO[Option[RenderedDoc]] =
    row(id).flatMap {
      case None => Option.empty[RenderedDoc].pure[ConnectionIO]
      case Some(d) =>
        (links(id, d.tenantId), linkedReceiptOcr(id, d.tenantId)).mapN { (ls, ocr) =>
          Some(buildRendered(id, d, ls, ocr, None))
        }
    }

  /** Extract bytes from `ObjectStore` when `extracted_text` is not yet cached, persist `extracted_text`, and render. */
  def renderWithStore(xa: Transactor[IO], storeOpt: Option[ObjectStore], id: UUID): IO[Option[RenderedDoc]] =
    row(id).transact(xa).flatMap {
      case None => IO.pure(None)
      case Some(d) =>
        val extractIo: IO[Option[String]] = (d.extractedText.filter(_.trim.nonEmpty), d.s3Key, storeOpt) match {
          case (some @ Some(_), _, _) => IO.pure(some)
          case (None, Some(s3Key), Some(store)) if s3Key.nonEmpty =>
            store.get(s3Key).attempt.flatMap {
              case Right(Some(bytes)) =>
                DocumentBodyExtractor.extract(d.name, d.contentType, bytes) match {
                  case Some(extracted) =>
                    cacheExtractedText(id, d.tenantId, extracted).transact(xa).as(Some(extracted))
                  case None => IO.pure(None)
                }
              case _ => IO.pure(None)
            }
          case _ => IO.pure(None)
        }
        for {
          extractedOpt <- extractIo
          pair <- (links(id, d.tenantId), linkedReceiptOcr(id, d.tenantId)).tupled.transact(xa)
        } yield {
          val (ls, ocr) = pair
          Some(buildRendered(id, d, ls, ocr, extractedOpt))
        }
    }

  def allIds: ConnectionIO[List[UUID]] =
    sql"select id from documents where deleted_at is null".query[UUID].to[List]
}

/** Issue #17 — OCR receipt & line-item renderer preserving `sourceDocumentId = receipts.document_id`. */
object ReceiptDocRenderer {
  private final case class R(
      tenantId: UUID,
      owner: Option[UUID],
      propertyId: Option[UUID],
      propName: Option[String],
      documentId: Option[UUID],
      kind: String,
      merchant: Option[String],
      totalMinor: Option[Long],
      currency: Option[String],
      status: String,
      ocrText: Option[String]
  )

  private def formatMinor(minorOpt: Option[Long], ccyOpt: Option[String]): Option[String] =
    minorOpt.map(m => f"${ccyOpt.getOrElse("GBP")} ${m / 100.0}%.2f")

  def render(id: UUID): ConnectionIO[Option[RenderedDoc]] =
    sql"""select r.tenant_id, r.owner_id, r.property_id, p.name, r.document_id,
                 r.kind, r.merchant, r.total_minor, r.currency, r.status, r.ocr_text
          from receipts r
          left join properties p on p.id = r.property_id and p.tenant_id = r.tenant_id
          where r.id = $id""".query[R].option.flatMap {
      case None => Option.empty[RenderedDoc].pure[ConnectionIO]
      case Some(r) =>
        sql"""select coalesce(description, ''), coalesce(brand_norm, ''), total_minor, currency,
                     coalesce(confirmed_category, suggested_category, '')
              from receipt_line_items
              where receipt_id = $id and tenant_id = ${r.tenantId}
              order by line_no nulls last"""
          .query[(String, String, Option[Long], Option[String], String)]
          .to[List]
          .map { lines =>
            val title = r.merchant.map(m => s"Receipt — $m").getOrElse(s"${r.kind.capitalize} receipt")
            val header = List(
              Some(title),
              formatMinor(r.totalMinor, r.currency).map(tot => s"total $tot"),
              r.propName.map(pn => s"property $pn"),
              Some(s"status ${r.status}"),
              r.ocrText.filter(_.nonEmpty).map(o => s"OCR: $o")
            ).flatten.mkString(". ")
            val lineTxt =
              if (lines.isEmpty) ""
              else {
                val rendered = lines
                  .map { case (desc, brand, amt, ccy, cat) =>
                    List(
                      Option(desc).filter(_.nonEmpty),
                      Option(brand).filter(b => b.nonEmpty && !desc.toLowerCase.contains(b)),
                      formatMinor(amt, ccy.orElse(r.currency)),
                      Option(cat).filter(_.nonEmpty).map(c => s"[$c]")
                    ).flatten.mkString(" ")
                  }
                  .filter(_.nonEmpty)
                  .mkString("; ")
                if (rendered.isEmpty) "" else s" Line items: $rendered."
              }
            Some(
              RenderedDoc(
                entityType = "receipt",
                entityId = id,
                owner = r.owner,
                property = r.propertyId,
                visibility = "household",
                title = title,
                body = header + lineTxt,
                tenantId = r.tenantId,
                sourceDocumentId = r.documentId
              )
            )
          }
    }

  def allIds: ConnectionIO[List[UUID]] =
    sql"select id from receipts".query[UUID].to[List]
}

/** Issue #17 — Principal/Manager-safe operational Finance renderers (`bills`, `expenses`, `budgets`).
  *
  * INVARIANT (`ADR-001`, `DEC-001`): General ledger tables (`gl_accounts`, `gl_transactions`, `gl_splits`, `ledger_*`)
  * are NEVER indexed here.
  */
object FinanceDocRenderers {
  private def money(minor: Long, ccy: String): String = f"$ccy ${minor / 100.0}%.2f"

  object BillDocRenderer {
    private final case class B(
        tenantId: UUID,
        owner: Option[UUID],
        propertyId: Option[UUID],
        propName: Option[String],
        payee: String,
        category: Option[String],
        amountMinor: Long,
        currency: String,
        frequency: Option[String],
        nextDue: Option[LocalDate],
        varianceFlag: Boolean
    )

    def render(id: UUID): ConnectionIO[Option[RenderedDoc]] =
      sql"""select b.tenant_id, b.owner_id, b.property_id, p.name, b.payee, b.category,
                   b.amount_minor, b.currency, b.frequency, b.next_due, b.variance_flag
            from bills b
            left join properties p on p.id = b.property_id and p.tenant_id = b.tenant_id
            where b.id = $id and b.deleted_at is null"""
        .query[B]
        .option
        .map(_.map { b =>
          val title = s"Bill — ${b.payee}"
          val body = List(
            Some(title),
            Some(s"amount ${money(b.amountMinor, b.currency)}"),
            b.category.map(c => s"category $c"),
            b.frequency.map(f => s"frequency $f"),
            b.nextDue.map(d => s"next due $d"),
            b.propName.map(pn => s"property $pn"),
            if (b.varianceFlag) Some("variance flagged") else None
          ).flatten.mkString(". ")
          RenderedDoc("bill", id, b.owner, b.propertyId, "household", title, body, b.tenantId)
        })

    def allIds: ConnectionIO[List[UUID]] =
      sql"select id from bills where deleted_at is null".query[UUID].to[List]
  }

  object ExpenseDocRenderer {
    private final case class E(
        tenantId: UUID,
        owner: Option[UUID],
        propertyId: Option[UUID],
        propName: Option[String],
        catName: Option[String],
        payee: Option[String],
        description: Option[String],
        amountMinor: Long,
        currency: String,
        incurredOn: Option[LocalDate],
        status: String
    )

    def render(id: UUID): ConnectionIO[Option[RenderedDoc]] =
      sql"""select e.tenant_id, e.owner_id, e.property_id, p.name, c.name,
                   e.payee, e.description, e.amount_minor, e.currency, e.incurred_on, e.status
            from expenses e
            left join properties p on p.id = e.property_id and p.tenant_id = e.tenant_id
            left join categories c on c.id = e.category_id and c.tenant_id = e.tenant_id
            where e.id = $id and e.deleted_at is null"""
        .query[E]
        .option
        .map(_.map { e =>
          val label = e.payee.orElse(e.description).getOrElse("Household expense")
          val title = s"Expense — $label"
          val body = List(
            Some(title),
            Some(s"amount ${money(e.amountMinor, e.currency)}"),
            e.description.filter(d => !e.payee.contains(d)),
            e.catName.map(c => s"category $c"),
            e.propName.map(pn => s"property $pn"),
            e.incurredOn.map(d => s"incurred on $d"),
            Some(s"status ${e.status}")
          ).flatten.mkString(". ")
          RenderedDoc("expense", id, e.owner, e.propertyId, "household", title, body, e.tenantId)
        })

    def allIds: ConnectionIO[List[UUID]] =
      sql"select id from expenses where deleted_at is null".query[UUID].to[List]
  }

  object BudgetDocRenderer {
    private final case class Bg(
        tenantId: UUID,
        owner: Option[UUID],
        propertyId: Option[UUID],
        propName: Option[String],
        catName: Option[String],
        period: String,
        amountMinor: Long,
        currency: String
    )

    def render(id: UUID): ConnectionIO[Option[RenderedDoc]] =
      sql"""select b.tenant_id, b.owner_id, b.property_id, p.name, c.name, b.period, b.amount_minor, b.currency
            from budgets b
            left join properties p on p.id = b.property_id and p.tenant_id = b.tenant_id
            left join categories c on c.id = b.category_id and c.tenant_id = b.tenant_id
            where b.id = $id and b.deleted_at is null"""
        .query[Bg]
        .option
        .map(_.map { b =>
          val scope = List(b.propName, b.catName).flatten match {
            case Nil => "Household"
            case xs => xs.mkString(" · ")
          }
          val title = s"Budget — $scope (${b.period})"
          val body = List(
            Some(title),
            Some(s"cap ${money(b.amountMinor, b.currency)} per ${b.period}"),
            b.propName.map(pn => s"property $pn"),
            b.catName.map(cn => s"category $cn")
          ).flatten.mkString(". ")
          RenderedDoc("budget", id, b.owner, b.propertyId, "household", title, body, b.tenantId)
        })

    def allIds: ConnectionIO[List[UUID]] =
      sql"select id from budgets where deleted_at is null".query[UUID].to[List]
  }
}
