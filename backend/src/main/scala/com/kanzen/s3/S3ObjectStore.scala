package com.kanzen.s3

import cats.effect.{IO, Resource}
import com.kanzen.obs.Observability
import software.amazon.awssdk.auth.credentials.{
  AwsBasicCredentials,
  AwsCredentialsProvider,
  DefaultCredentialsProvider,
  StaticCredentialsProvider
}
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model._

import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/** F05 / #7 — Persistent write-once S3 blob store:
  *   - Uses AWS `DefaultCredentialsProvider` (EC2 instance role / IMDSv2 / ECS / env chain) whenever static keys are
  *     blank, while preserving `StaticCredentialsProvider` + path-style override for LocalStack/custom endpoints.
  *   - Enforces race-safe write-once immutability via conditional `If-None-Match: "*"` puts + per-key synchronization
  *     (aligned with S3 Object Lock GOVERNANCE retention in `terraform/kanzen/data.tf`).
  *   - Generates signed `/api/blobs` download URLs rooted at the API hostname (`publicBaseUrl`, e.g.
  *     `https://api.kanzen.family`).
  */
object S3ObjectStore {

  /** Exposed for unit testing (#7 AC1 & AC6): selects static credentials only when both accessKey and secretKey are
    * explicitly non-blank; otherwise falls back to AWS `DefaultCredentialsProvider` (instance profile / IAM role).
    */
  private[s3] def credentialsProviderFor(accessKey: String, secretKey: String): AwsCredentialsProvider = {
    val ak = Option(accessKey).map(_.trim).getOrElse("")
    val sk = Option(secretKey).map(_.trim).getOrElse("")
    if (ak.nonEmpty && sk.nonEmpty)
      StaticCredentialsProvider.create(AwsBasicCredentials.create(ak, sk))
    else
      DefaultCredentialsProvider.create()
  }

  def resource(
      baseUrl: String,
      secret: String,
      region: String,
      endpoint: Option[String],
      bucket: String,
      accessKey: String,
      secretKey: String
  ): Resource[IO, ObjectStore] =
    Resource
      .make(IO.blocking {
        val b = S3Client
          .builder()
          .httpClient(UrlConnectionHttpClient.create())
          .region(Region.of(region))
          .credentialsProvider(credentialsProviderFor(accessKey, secretKey))
        endpoint.map(_.trim).filter(_.nonEmpty).foreach { e =>
          b.endpointOverride(URI.create(e))
          b.forcePathStyle(true)
        }
        b.build()
      })(c => IO.blocking(c.close()))
      .evalTap(client =>
        // Only auto-create bucket against local/custom endpoints; production buckets are managed by Terraform (#7).
        if (endpoint.exists(_.trim.nonEmpty)) ensureBucket(client, bucket) else IO.unit
      )
      .map(client => store(client, bucket, baseUrl, secret))

  private def ensureBucket(client: S3Client, bucket: String): IO[Unit] =
    IO.blocking {
      try { client.headBucket(HeadBucketRequest.builder().bucket(bucket).build()); () }
      catch {
        case _: NoSuchBucketException => client.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); ()
        case e: S3Exception if e.statusCode() == 404 =>
          client.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); ()
      }
    }

  def store(client: S3Client, bucket: String, baseUrl: String, secret: String): ObjectStore =
    new ObjectStore {
      private val keyLocks = new ConcurrentHashMap[String, AnyRef]()

      private def headExists(key: String): Boolean =
        try {
          client.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build())
          Observability.recordS3("head", ok = true)
          true
        } catch {
          case e: S3Exception if e.statusCode() == 404 =>
            Observability.recordS3("head", ok = true)
            false
          case e: Throwable =>
            Observability.recordS3("head", ok = false)
            throw e
        }

      def put(key: String, contentType: String, bytes: Array[Byte]): IO[Unit] =
        IO.blocking {
          val lock = keyLocks.computeIfAbsent(key, _ => new AnyRef)
          try {
            lock.synchronized {
              if (headExists(key)) {
                throw new IllegalStateException(s"object exists (write-once): $key")
              }
              try {
                client.putObject(
                  PutObjectRequest
                    .builder()
                    .bucket(bucket)
                    .key(key)
                    .contentType(contentType)
                    .overrideConfiguration(b => { b.putHeader("If-None-Match", "*"); () })
                    .build(),
                  RequestBody.fromBytes(bytes)
                )
                Observability.recordS3("put", ok = true)
              } catch {
                case e: S3Exception if e.statusCode() == 412 || e.statusCode() == 409 =>
                  throw new IllegalStateException(s"object exists (write-once): $key", e)
                case e: Throwable =>
                  Observability.recordS3("put", ok = false)
                  throw e
              }
            }
          } finally {
            keyLocks.remove(key, lock)
            ()
          }
        }

      def getObject(key: String): IO[Option[(String, Array[Byte])]] =
        IO.blocking {
          try {
            val resp = client.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key).build())
            Observability.recordS3("get", ok = true)
            Some((Option(resp.response().contentType()).getOrElse("application/octet-stream"), resp.asByteArray()))
          } catch {
            case _: NoSuchKeyException =>
              Observability.recordS3("get", ok = true)
              None
            case e: S3Exception if e.statusCode() == 404 =>
              Observability.recordS3("get", ok = true)
              None
            case e: Throwable =>
              Observability.recordS3("get", ok = false)
              throw e
          }
        }

      def get(key: String): IO[Option[Array[Byte]]] = getObject(key).map(_.map(_._2))
      def exists(key: String): IO[Boolean] = IO.blocking(headExists(key))
      def presignGet(key: String, ttlSeconds: Int): IO[String] = ObjectStore.servedUrl(baseUrl, secret, key, ttlSeconds)
    }
}
