package com.kanzen.asset

import io.circe.{Json, JsonObject}
import io.circe.syntax._

import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.util.UUID
import scala.util.Try

final case class TemplateEnumOption(
    id: String,
    value: String,
    label: String,
    sortOrder: Int = 0,
    deprecated: Boolean = false
)

final case class FieldDef(
    key: String,
    fieldType: String,
    required: Boolean,
    displayLabel: Option[String] = None,
    options: List[TemplateEnumOption] = Nil
)

/** F22 / #29 — validate an asset's JSONB `attributes` against its category template (trunk + freehand), including
  * `enum` / `select` stable option IDs, deprecation checks, and per-field `displayLabel` metadata.
  */
object TemplateService {
  val SupportedTypes: Set[String] =
    Set("string", "text", "number", "money", "bool", "date", "url", "enum", "select")

  def stableOptionId(fieldKey: String, value: String): String =
    UUID.nameUUIDFromBytes(s"tpl-opt:$fieldKey:${value.trim.toLowerCase}".getBytes(StandardCharsets.UTF_8)).toString

  def normalizeOptions(fieldKey: String, raw: List[TemplateEnumOption]): List[TemplateEnumOption] =
    raw.zipWithIndex
      .flatMap { case (opt, idx) =>
        val v = opt.value.trim
        if (v.isEmpty) None
        else {
          val lbl = if (opt.label.trim.isEmpty) v else opt.label.trim
          val id = if (opt.id.trim.isEmpty) stableOptionId(fieldKey, v) else opt.id.trim
          val order = if (opt.sortOrder == 0 && idx > 0) idx else opt.sortOrder
          Some(TemplateEnumOption(id, v, lbl, order, opt.deprecated))
        }
      }
      .sortBy(o => (o.sortOrder, o.label.toLowerCase))

  def parseOptions(fieldKey: String, json: Json): List[TemplateEnumOption] =
    json.asArray.toList.flatten.zipWithIndex.flatMap { case (item, idx) =>
      item.asString match {
        case Some(s) if s.trim.nonEmpty =>
          val v = s.trim
          Some(TemplateEnumOption(stableOptionId(fieldKey, v), v, v, idx, deprecated = false))
        case _ =>
          val c = item.hcursor
          c.get[String]("value").toOption.map(_.trim).filter(_.nonEmpty).map { v =>
            val id = c.get[String]("id").toOption.map(_.trim).filter(_.nonEmpty).getOrElse(stableOptionId(fieldKey, v))
            val lbl = c.get[String]("label").toOption.map(_.trim).filter(_.nonEmpty).getOrElse(v)
            val order = c.get[Int]("sortOrder").toOption.getOrElse(idx)
            val dep = c.get[Boolean]("deprecated").toOption.getOrElse(false)
            TemplateEnumOption(id, v, lbl, order, dep)
          }
      }
    }

  def parseSchema(schema: Json): List[FieldDef] =
    schema.asArray.toList.flatten.flatMap { j =>
      val c = j.hcursor
      for {
        k <- c.get[String]("key").toOption
        t <- c.get[String]("type").toOption
      } yield {
        val req = c.get[Boolean]("required").toOption.getOrElse(false)
        val disp = c.get[Option[String]]("displayLabel").toOption.flatten.map(_.trim).filter(_.nonEmpty)
        val opts = c
          .downField("options")
          .focus
          .orElse(c.downField("enumValues").focus)
          .map(parseOptions(k, _))
          .getOrElse(Nil)
          .sortBy(o => (o.sortOrder, o.label.toLowerCase))
        FieldDef(k, t, req, disp, opts)
      }
    }

  def toJson(fields: List[FieldDef]): Json =
    Json.fromValues(fields.map { f =>
      val normalizedOpts = normalizeOptions(f.key, f.options)
      val base = List[(String, Json)](
        "key" -> Json.fromString(f.key),
        "type" -> Json.fromString(f.fieldType),
        "required" -> Json.fromBoolean(f.required)
      )
      val withLabel =
        f.displayLabel.map(_.trim).filter(_.nonEmpty).fold(base)(l => base :+ ("displayLabel" -> l.asJson))
      val withOpts =
        if (normalizedOpts.nonEmpty || f.fieldType == "enum" || f.fieldType == "select")
          withLabel :+ (
            "options" -> Json.fromValues(
              normalizedOpts.map(o =>
                Json.obj(
                  "id" -> Json.fromString(o.id),
                  "value" -> Json.fromString(o.value),
                  "label" -> Json.fromString(o.label),
                  "sortOrder" -> Json.fromInt(o.sortOrder),
                  "deprecated" -> Json.fromBoolean(o.deprecated)
                )
              )
            )
          )
        else withLabel
      Json.fromJsonObject(JsonObject.fromIterable(withOpts))
    })

  def validate(attrs: Json, fields: List[FieldDef]): List[String] = {
    val obj = attrs.asObject.map(_.toMap).getOrElse(Map.empty[String, Json])
    fields.flatMap { f =>
      obj.get(f.key) match {
        case None =>
          if (f.required) List(s"missing required: ${f.key}") else Nil
        case Some(value) if value.isNull =>
          if (f.required) List(s"missing required: ${f.key}") else Nil
        case Some(value) =>
          validateFieldValue(f, value)
      }
    }
  }

  private def validateFieldValue(f: FieldDef, v: Json): List[String] = f.fieldType match {
    case "string" | "text" =>
      if (v.isString) Nil else List(s"wrong type for ${f.key}: expected ${f.fieldType}")
    case "number" | "money" =>
      if (v.isNumber) Nil else List(s"wrong type for ${f.key}: expected ${f.fieldType}")
    case "bool" =>
      if (v.isBoolean) Nil else List(s"wrong type for ${f.key}: expected ${f.fieldType}")
    case "date" =>
      v.asString match {
        case Some(s) if s.trim.isEmpty && !f.required => Nil
        case Some(s) if Try(LocalDate.parse(s.trim)).isSuccess => Nil
        case _ => List(s"wrong type for ${f.key}: expected ISO date")
      }
    case "url" =>
      v.asString match {
        case Some(s) if s.trim.isEmpty && !f.required => Nil
        case Some(s) if s.startsWith("http://") || s.startsWith("https://") => Nil
        case _ => List(s"wrong type for ${f.key}: expected url")
      }
    case "enum" | "select" =>
      v.asString match {
        case None => List(s"wrong type for ${f.key}: expected ${f.fieldType}")
        case Some(raw) =>
          val s = raw.trim
          if (f.options.isEmpty) Nil
          else {
            f.options.find(_.value == s) match {
              case Some(opt) if opt.deprecated =>
                List(s"deprecated option '$s' for ${f.key}")
              case Some(_) => Nil
              case None =>
                val active = f.options.filterNot(_.deprecated).map(_.value).mkString(", ")
                List(s"invalid option '$s' for ${f.key}: allowed [$active]")
            }
          }
      }
    case _ => Nil
  }
}
