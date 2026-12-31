package functional

import otoroshi.next.plugins.{JsonSchemaValidator, JsonSchemaValidatorConfig}
import otoroshi.utils.syntax.implicits.BetterSyntax
import play.api.libs.json.{JsArray, JsObject, JsValue, Json}

import scala.concurrent.duration.*

// what a validation can cost, whatever the schema and the document
class JsonSchemaLimitsSpec extends org.scalatest.wordspec.AnyWordSpec with org.scalatest.matchers.must.Matchers {

  // a filter, that can contain others
  private def filter(keyword: String): String = Json.stringify(
    Json.obj(
      "$ref"  -> "#/$defs/filter",
      "$defs" -> Json.obj(
        "filter" -> Json.obj(
          keyword -> Json.arr(
            branch("and", Json.obj("and" -> children)),
            branch("or", Json.obj("and" -> children, "or" -> children)),
            branch("field", Json.obj("and" -> children, "field" -> Json.obj("type" -> "string")))
          )
        )
      )
    )
  )

  private def children: JsObject = Json.obj("type" -> "array", "items" -> Json.obj("$ref" -> "#/$defs/filter"))

  private def branch(required: String, properties: JsObject): JsObject =
    Json.obj("type" -> "object", "required" -> Json.arr(required), "properties" -> properties)

  private def nested(depth: Int, leaf: JsValue): JsValue =
    (1 to depth).foldLeft(leaf)((acc, _) => Json.obj("and" -> Json.arr(acc)))

  private def validate(schema: String, document: String): Either[Seq[String], Unit] = {
    val start  = System.nanoTime()
    val result = JsonSchemaValidator.validate(document, JsonSchemaValidatorConfig(schema.some))
    (System.nanoTime() - start).nanos.toMillis must be < 5000L
    result
  }

  private val tooComplex = Left(Seq("validation error: the document is too complex for the schema"))

  Seq("oneOf", "anyOf").foreach { keyword =>
    s"A schema that contains itself in a $keyword" should {

      "accept the documents it describes" in {
        validate(filter(keyword), Json.stringify(nested(4, Json.obj("field" -> "a")))) mustBe Right(())
      }

      "list the first errors of a small document" in {
        val errors = validate(filter(keyword), Json.stringify(nested(4, Json.obj("field" -> 1)))).swap.toOption.get
        errors.size mustBe 101
        errors.last must endWith("other errors")
      }

      "refuse a deep document without evaluating all of it" in {
        Seq(12, 60, 200).foreach { depth =>
          validate(filter(keyword), Json.stringify(nested(depth, Json.obj("field" -> 1)))) mustBe tooComplex
        }
      }
    }
  }

  "A schema that contains itself twice, without errors to keep" should {
    "refuse a deep document without evaluating all of it" in {
      val twice    = Json.obj("properties" -> Json.obj("child" -> Json.obj("$ref" -> "#/$defs/node")))
      val schema   = Json.obj("$ref" -> "#/$defs/node", "$defs" -> Json.obj("node" -> Json.obj("allOf" -> Json.arr(twice, twice))))
      val document = (1 to 60).foldLeft(Json.obj())((acc, _) => Json.obj("child" -> acc))
      validate(Json.stringify(schema), Json.stringify(document)) mustBe tooComplex
    }
  }

  "A large document" should {

    "be accepted when it is valid, whatever the branches it does not match" in {
      val nullable = Json.obj("oneOf" -> Json.arr(Json.obj("type" -> "null"), Json.obj("type" -> "string")))
      val schema   = Json.obj("type" -> "array", "items" -> Json.obj("properties" -> Json.obj("a" -> nullable, "b" -> nullable)))
      val document = JsArray((1 to 50000).map(i => Json.obj("a" -> s"value $i", "b" -> s"value $i")))
      validate(Json.stringify(schema), Json.stringify(document)) mustBe Right(())
    }

    "have its first errors listed when it is not" in {
      val schema = Json.obj("type" -> "array", "items" -> Json.obj("type" -> "string"))
      val errors = validate(Json.stringify(schema), Json.stringify(JsArray((1 to 1000).map(i => Json.toJson(i))))).swap.toOption.get
      errors.size mustBe 101
      errors.last mustBe "900 other errors"
    }
  }

  "A document nested deeper than what the parser reads" should {
    "be refused" in {
      val document = "[" * 100000 + "]" * 100000
      validate("""{"type":"array"}""", document).isLeft mustBe true
    }
  }
}
