package com.kanzen.search

import cats.effect.IO
import com.kanzen.mail.AwsSigV4
import com.typesafe.config.{Config, ConfigFactory}
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax._

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.time.{Duration, Instant}

/** Issue #17 — Semantic vector embedding seam (128-dim L2-normalized vectors stored in portable `double precision[]`
  * with optional `pgvector` compatibility).
  */
trait EmbeddingProvider {
  def dimension: Int = EmbeddingProvider.Dim
  def embedSync(text: String): List[Double]
  def embed(text: String): IO[List[Double]] = IO.pure(embedSync(text))
}

object EmbeddingProvider {
  val Dim: Int = 128

  def l2Normalize(raw: Array[Double]): List[Double] = {
    var sumSq = 0.0
    var i = 0
    while (i < raw.length) {
      sumSq += raw(i) * raw(i)
      i += 1
    }
    if (sumSq <= 1e-12) List.fill(raw.length)(0.0)
    else {
      val inv = 1.0 / math.sqrt(sumSq)
      raw.map(_ * inv).toList
    }
  }

  def resizeAndNormalize(values: Vector[Double], targetDim: Int = Dim): List[Double] = {
    val arr = new Array[Double](targetDim)
    if (values.nonEmpty) {
      var i = 0
      while (i < values.length) {
        arr(i % targetDim) += values(i)
        i += 1
      }
    }
    l2Normalize(arr)
  }

  def cosineSimilarity(a: List[Double], b: List[Double]): Double = {
    val itA = a.iterator
    val itB = b.iterator
    var dot = 0.0
    while (itA.hasNext && itB.hasNext) {
      dot += itA.next() * itB.next()
    }
    dot
  }

  def fromEnvOrDefault(
      cfg: Config = ConfigFactory.load(),
      env: Map[String, String] = sys.env
  ): EmbeddingProvider =
    BedrockEmbedConfig
      .fromConfig(cfg, env)
      .map(new HttpBedrockEmbeddingProvider(_))
      .getOrElse(HashedSemanticEmbeddingProvider)
}

/** Deterministic offline 128-dim L2-normalized semantic embedding provider combining stemmed lexical tokens, curated
  * household/finance/asset domain concept clusters (so paraphrase & synonym queries match with zero word overlap), word
  * bigrams, and character 3/4-grams.
  */
object HashedSemanticEmbeddingProvider extends EmbeddingProvider {

  private val stopWords: Set[String] = Set(
    "a",
    "an",
    "the",
    "and",
    "or",
    "but",
    "if",
    "in",
    "on",
    "at",
    "to",
    "for",
    "of",
    "with",
    "by",
    "from",
    "about",
    "into",
    "is",
    "are",
    "was",
    "were",
    "be",
    "been",
    "being",
    "do",
    "does",
    "did",
    "have",
    "has",
    "had",
    "what",
    "which",
    "who",
    "whom",
    "when",
    "where",
    "why",
    "how",
    "my",
    "our",
    "your",
    "their",
    "me",
    "we",
    "i",
    "you",
    "tell",
    "show",
    "find",
    "please",
    "can",
    "could",
    "would",
    "that",
    "this",
    "these",
    "those",
    "any",
    "all"
  )

  private val conceptClusters: Map[String, List[String]] = {
    val groups: List[(String, List[String])] = List(
      "concept_hvac_heating" -> List(
        "boiler",
        "heating",
        "hvac",
        "furnace",
        "radiator",
        "thermostat",
        "plumbing",
        "plumber",
        "flue",
        "gas",
        "waterheater",
        "cylinder",
        "pressurisation",
        "valve",
        "viessmann",
        "vaillant",
        "worcester"
      ),
      "concept_vehicle_auto" -> List(
        "car",
        "cars",
        "vehicle",
        "vehicles",
        "automobile",
        "motor",
        "suv",
        "fleet",
        "mot",
        "chassis",
        "tyre",
        "tyres",
        "garage",
        "mileage",
        "rover",
        "mercedes",
        "porsche",
        "ferrari",
        "aston"
      ),
      "concept_horology_watch" -> List(
        "watch",
        "watches",
        "timepiece",
        "horology",
        "chronograph",
        "calibre",
        "wristwatch",
        "bezel",
        "dial",
        "patek",
        "audemars",
        "rolex",
        "breguet",
        "tourbillon"
      ),
      "concept_fine_art" -> List(
        "art",
        "artwork",
        "painting",
        "canvas",
        "sculpture",
        "gallery",
        "frame",
        "exhibition",
        "oil",
        "lithograph",
        "provenance",
        "appraisal",
        "sothebys",
        "christies"
      ),
      "concept_housekeeping_staff" -> List(
        "housekeeper",
        "housekeeping",
        "cleaner",
        "cleaning",
        "domestic",
        "maid",
        "laundry",
        "linen",
        "steward",
        "staff",
        "caretaker"
      ),
      "concept_immigration_permit" -> List(
        "permit",
        "visa",
        "immigration",
        "passport",
        "righttowork",
        "sponsor",
        "sponsorship",
        "workpermit",
        "renewal",
        "expiry",
        "expire",
        "expiring",
        "mom"
      ),
      "concept_insurance_cover" -> List(
        "insurance",
        "insured",
        "insurer",
        "policy",
        "underwriter",
        "cover",
        "coverage",
        "indemnity",
        "premium",
        "hiscox",
        "chubb"
      ),
      "concept_legal_deed" -> List(
        "deed",
        "title",
        "lease",
        "leasehold",
        "freehold",
        "conveyance",
        "solicitor",
        "covenant",
        "contract",
        "agreement",
        "legal",
        "landregistry"
      ),
      "concept_receipt_commercial" -> List(
        "receipt",
        "receipts",
        "invoice",
        "merchant",
        "supermarket",
        "grocery",
        "groceries",
        "till",
        "vat",
        "purchase",
        "bought",
        "waitrose",
        "harrods",
        "selfridges",
        "fortnum"
      ),
      "concept_utility_bill" -> List(
        "bill",
        "bills",
        "utility",
        "utilities",
        "electricity",
        "electric",
        "power",
        "energy",
        "water",
        "broadband",
        "counciltax",
        "tariff",
        "standingcharge"
      ),
      "concept_expense_spend" -> List(
        "expense",
        "expenses",
        "spend",
        "spent",
        "spending",
        "outlay",
        "cost",
        "reimbursement",
        "disbursement",
        "payment",
        "paid"
      ),
      "concept_budget_plan" -> List(
        "budget",
        "budgets",
        "allowance",
        "cap",
        "allocation",
        "variance",
        "forecast",
        "ceiling"
      ),
      "concept_defect_repair" -> List(
        "defect",
        "snag",
        "leak",
        "leaking",
        "damp",
        "crack",
        "broken",
        "fault",
        "faulty",
        "repair",
        "fix",
        "damage",
        "moisture"
      ),
      "concept_wine_cellar" -> List(
        "wine",
        "wines",
        "cellar",
        "vintage",
        "bordeaux",
        "burgundy",
        "champagne",
        "bottle",
        "case",
        "enprimeur"
      ),
      "concept_musical_instrument" -> List(
        "guitar",
        "guitars",
        "instrument",
        "fender",
        "gibson",
        "piano",
        "violin",
        "luthier",
        "acoustic",
        "amplifier"
      ),
      "concept_roof_structure" -> List(
        "roof",
        "roofing",
        "gutter",
        "chimney",
        "slate",
        "flashing",
        "terrace",
        "balcony",
        "facade",
        "masonry"
      ),
      "concept_security_alarm" -> List(
        "alarm",
        "cctv",
        "security",
        "lock",
        "safe",
        "vault",
        "keypad",
        "fob",
        "accesscontrol",
        "intruder"
      )
    )
    groups
      .flatMap { case (concept, terms) =>
        terms.map(t => t -> concept) ++ terms.map(t => lightStem(t) -> concept)
      }
      .groupMap(_._1)(_._2)
      .view
      .mapValues(_.distinct)
      .toMap
  }

  def lightStem(word: String): String = {
    val w = word.toLowerCase
    if (w.length <= 3) w
    else if (w.endsWith("ies") && w.length > 4) w.dropRight(3) + "y"
    else if (w.endsWith("ing") && w.length > 5) w.dropRight(3)
    else if (w.endsWith("ed") && w.length > 4) w.dropRight(2)
    else if (w.endsWith("es") && w.length > 4) w.dropRight(2)
    else if (w.endsWith("s") && !w.endsWith("ss") && w.length > 3) w.dropRight(1)
    else w
  }

  def tokenize(text: String): List[String] =
    text.toLowerCase
      .split("[^a-z0-9]+")
      .iterator
      .filter(t => t.length >= 2 && !stopWords.contains(t))
      .toList

  private def fnv1a64(s: String): Long = {
    var h = 0xcbf29ce484222325L
    var i = 0
    while (i < s.length) {
      h ^= s.charAt(i).toLong
      h *= 0x100000001b3L
      i += 1
    }
    h
  }

  private def addFeature(vec: Array[Double], feature: String, weight: Double): Unit = {
    val h = fnv1a64(feature)
    val idx1 = ((h & 0x7fffffffL) % EmbeddingProvider.Dim).toInt
    val sign1 = if (((h >>> 32) & 1L) == 0L) 1.0 else -1.0
    vec(idx1) += sign1 * weight

    // Secondary hash bucket reduces collision variance in 128-dim projections
    val h2 = fnv1a64("2:" + feature)
    val idx2 = ((h2 & 0x7fffffffL) % EmbeddingProvider.Dim).toInt
    val sign2 = if (((h2 >>> 32) & 1L) == 0L) 1.0 else -1.0
    vec(idx2) += sign2 * (weight * 0.5)
  }

  override def embedSync(text: String): List[Double] = {
    val vec = new Array[Double](EmbeddingProvider.Dim)
    val rawTokens = tokenize(text)
    if (rawTokens.isEmpty) return List.fill(EmbeddingProvider.Dim)(0.0)

    val stems = rawTokens.map(lightStem)

    // 1. Exact tokens + light stems (high weight)
    rawTokens.foreach(t => addFeature(vec, s"w:$t", 2.2))
    stems.foreach(s => addFeature(vec, s"s:$s", 2.8))

    // 2. Domain semantic concept clusters (enables paraphrase & zero-overlap synonym recall)
    (rawTokens ++ stems).distinct.foreach { tok =>
      conceptClusters.getOrElse(tok, Nil).foreach { concept =>
        addFeature(vec, s"c:$concept", 3.4)
      }
    }

    // 3. Word bigrams (phrase structure)
    stems.sliding(2).foreach {
      case List(a, b) => addFeature(vec, s"bg:$a:$b", 1.4)
      case _ => ()
    }

    // 4. Character 4-grams (subword/morphology/OCR typo resilience)
    rawTokens.filter(_.length >= 4).foreach { tok =>
      val padded = s"^$tok$$"
      var i = 0
      while (i + 4 <= padded.length) {
        addFeature(vec, s"g4:${padded.substring(i, i + 4)}", 0.45)
        i += 1
      }
    }

    EmbeddingProvider.l2Normalize(vec)
  }
}

final case class BedrockEmbedConfig(
    endpoint: String,
    modelId: String,
    region: String,
    accessKey: Option[String],
    secretKey: Option[String]
)

object BedrockEmbedConfig {
  def fromConfig(cfg: Config = ConfigFactory.load(), env: Map[String, String] = sys.env): Option[BedrockEmbedConfig] = {
    def get(cfgPath: String, envKey: String, default: String = ""): String =
      env.get(envKey).filter(_.nonEmpty).getOrElse(if (cfg.hasPath(cfgPath)) cfg.getString(cfgPath).trim else default)

    val endpoint = get("kanzen.bedrock.embed-endpoint", "KANZEN_BEDROCK_EMBED_ENDPOINT")
    if (endpoint.isEmpty) None
    else {
      val modelId = get("kanzen.bedrock.embed-model", "KANZEN_BEDROCK_EMBED_MODEL", "amazon.titan-embed-text-v2:0")
      val region = get("kanzen.bedrock.region", "KANZEN_BEDROCK_REGION", "eu-west-1")
      val ak = Some(get("kanzen.bedrock.access-key", "KANZEN_BEDROCK_ACCESS_KEY")).filter(_.nonEmpty)
      val sk = Some(get("kanzen.bedrock.secret-key", "KANZEN_BEDROCK_SECRET_KEY")).filter(_.nonEmpty)
      Some(BedrockEmbedConfig(endpoint.stripSuffix("/"), modelId, region, ak, sk))
    }
  }
}

/** Live HTTP Bedrock embedding client supporting Amazon Titan Text Embeddings v2 (`{"inputText":...}` →
  * `{"embedding":[...]}`) and Cohere Embed v3 (`{"texts":[...]}` → `{"embeddings":[[...]]}`), with SigV4 signing when
  * AWS credentials are provided.
  */
final class HttpBedrockEmbeddingProvider(
    cfg: BedrockEmbedConfig,
    client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
    clock: () => Instant = () => Instant.now()
) extends EmbeddingProvider {

  private val isCohere: Boolean = cfg.modelId.toLowerCase.contains("cohere")

  override def embedSync(text: String): List[Double] =
    HashedSemanticEmbeddingProvider.embedSync(text)

  override def embed(text: String): IO[List[Double]] = {
    val clipped = text.take(8000)
    val uri = URI.create(s"${cfg.endpoint}/model/${cfg.modelId}/invoke")
    val reqJson =
      if (isCohere)
        Json.obj(
          "texts" -> List(clipped).asJson,
          "input_type" -> "search_query".asJson
        )
      else
        Json.obj(
          "inputText" -> clipped.asJson,
          "dimensions" -> EmbeddingProvider.Dim.asJson,
          "normalize" -> true.asJson
        )
    val bodyBytes = reqJson.noSpaces.getBytes(StandardCharsets.UTF_8)
    val contentType = "application/json"

    val headers: Map[String, String] = (cfg.accessKey, cfg.secretKey) match {
      case (Some(ak), Some(sk)) =>
        AwsSigV4
          .sign("POST", uri, bodyBytes, contentType, cfg.region, "bedrock", ak, sk, now = clock())
          .headers + ("accept" -> contentType)
      case _ =>
        Map("content-type" -> contentType, "accept" -> contentType)
    }

    IO.blocking {
      val b = HttpRequest
        .newBuilder(uri)
        .timeout(Duration.ofSeconds(15))
        .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes))
      headers.foreach { case (k, v) => b.header(k, v) }
      client.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
    }.flatMap { resp =>
      val code = resp.statusCode()
      val raw = Option(resp.body()).getOrElse("")
      if (code < 200 || code >= 300)
        IO.raiseError(new RuntimeException(s"Bedrock embedding failed ($code): ${raw.take(300)}"))
      else
        parse(raw).toOption match {
          case None => IO.raiseError(new RuntimeException("Invalid JSON from Bedrock embedding endpoint"))
          case Some(doc) =>
            val vecOpt = doc.hcursor
              .get[Vector[Double]]("embedding")
              .toOption
              .orElse(doc.hcursor.downField("embeddings").downArray.as[Vector[Double]].toOption)
            vecOpt match {
              case Some(v) if v.nonEmpty => IO.pure(EmbeddingProvider.resizeAndNormalize(v, EmbeddingProvider.Dim))
              case _ => IO.raiseError(new RuntimeException("Missing embedding vector in Bedrock response"))
            }
        }
    }
  }
}
