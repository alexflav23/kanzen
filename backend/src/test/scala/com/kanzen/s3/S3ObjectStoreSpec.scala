package com.kanzen.s3

import cats.effect.IO
import cats.syntax.all._
import software.amazon.awssdk.auth.credentials.{DefaultCredentialsProvider, StaticCredentialsProvider}
import software.amazon.awssdk.core.ResponseBytes
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model._
import weaver.SimpleIOSuite

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Issue #7 — Production S3 credentials, API-hosted signed download URLs, and race-safe `If-None-Match: "*"` write-once
  * immutability.
  */
object S3ObjectStoreSpec extends SimpleIOSuite {

  /** Minimal in-process S3Client proxy verifying `If-None-Match: "*"` and simulating conditional S3 object creation. */
  private def fakeS3Client(
      objects: ConcurrentHashMap[String, (String, Array[Byte])],
      putCalls: AtomicInteger
  ): S3Client = {
    val handler = new InvocationHandler {
      override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef =
        method.getName match {
          case "headObject" =>
            val req = args(0).asInstanceOf[HeadObjectRequest]
            if (objects.containsKey(req.key())) HeadObjectResponse.builder().build()
            else throw S3Exception.builder().statusCode(404).message("Not Found").build()
          case "putObject" =>
            val req = args(0).asInstanceOf[PutObjectRequest]
            val body = args(1).asInstanceOf[RequestBody]
            val ifNoneMatch =
              if (req.overrideConfiguration().isPresent)
                Option(req.overrideConfiguration().get().headers().get("If-None-Match")).map(_.get(0)).getOrElse("")
              else ""
            if (ifNoneMatch != "*") {
              throw new AssertionError(s"Expected If-None-Match='*' header on PutObjectRequest, got '$ifNoneMatch'")
            }
            val bytes = body.contentStreamProvider().newStream().readAllBytes()
            val ct = Option(req.contentType()).getOrElse("application/octet-stream")
            val prev = objects.putIfAbsent(req.key(), (ct, bytes))
            if (prev != null) {
              throw S3Exception.builder().statusCode(412).message("Precondition Failed").build()
            }
            putCalls.incrementAndGet()
            PutObjectResponse.builder().build()
          case "getObjectAsBytes" =>
            val req = args(0).asInstanceOf[GetObjectRequest]
            Option(objects.get(req.key())) match {
              case None => throw NoSuchKeyException.builder().statusCode(404).message("NoSuchKey").build()
              case Some((ct, bytes)) =>
                ResponseBytes.fromByteArray(GetObjectResponse.builder().contentType(ct).build(), bytes)
            }
          case "close" => null
          case other => throw new UnsupportedOperationException(s"Unexpected S3Client method: $other")
        }
    }
    Proxy
      .newProxyInstance(classOf[S3Client].getClassLoader, Array(classOf[S3Client]), handler)
      .asInstanceOf[S3Client]
  }

  pureTest(
    "uses DefaultCredentialsProvider when static keys are blank (EC2 instance role) and StaticCredentialsProvider locally (#7)"
  ) {
    val prodProvider = S3ObjectStore.credentialsProviderFor("", "")
    val whitespaceProvider = S3ObjectStore.credentialsProviderFor("   ", "")
    val localProvider = S3ObjectStore.credentialsProviderFor("test", "test")

    expect(prodProvider.isInstanceOf[DefaultCredentialsProvider]) and
      expect(whitespaceProvider.isInstanceOf[DefaultCredentialsProvider]) and
      expect(localProvider.isInstanceOf[StaticCredentialsProvider])
  }

  test("signed download URLs resolve through the configured API hostname, not the SPA root (#7)") {
    val objects = new ConcurrentHashMap[String, (String, Array[Byte])]()
    val puts = new AtomicInteger(0)
    val st =
      S3ObjectStore.store(fakeS3Client(objects, puts), "kanzen-prod-documents", "https://api.kanzen.family", "sec-123")
    st.presignGet("docs/deed.pdf", 300).map { url =>
      expect(url.startsWith("https://api.kanzen.family/api/blobs/"))
    }
  }

  test("concurrent puts to the same key send If-None-Match: '*' and guarantee race-safe write-once immutability (#7)") {
    val objects = new ConcurrentHashMap[String, (String, Array[Byte])]()
    val puts = new AtomicInteger(0)
    val st =
      S3ObjectStore.store(fakeS3Client(objects, puts), "kanzen-prod-documents", "https://api.kanzen.family", "sec-123")

    for {
      outcomes <- (1 to 16).toList.parTraverse { i =>
        st.put("docs/immutable-contract.pdf", "application/pdf", s"payload-$i".getBytes("UTF-8")).attempt
      }
      stored <- st.getObject("docs/immutable-contract.pdf")
    } yield {
      val successes = outcomes.count(_.isRight)
      val failures = outcomes.collect { case Left(e) => e }
      expect(successes == 1) and
        expect(failures.size == 15) and
        expect(failures.forall(_.isInstanceOf[IllegalStateException])) and
        expect(puts.get() == 1) and
        expect(stored.exists(_._1 == "application/pdf"))
    }
  }
}
