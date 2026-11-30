package spec

import rapid._

import java.io.File
import java.nio.file.Files
import scala.concurrent.duration.DurationInt

class StreamJvmSpec extends AbstractBlockingStreamSpec {
  "Stream (JVM-only)" should {
    "do something every N millis" in {
      // Each value after the first is let through only once the sampler has seen the one before it, so the stream
      // moves at the sampler's pace whatever the machine's load, and the sampler must run, again and again, while the
      // stream does. A count of samples in a second (8 to 14) failed when sleeps ran long.
      val count = 10
      val seen = (0 to count).map(_ => Task.completable[Unit])
      val checks = new java.util.concurrent.ConcurrentLinkedQueue[Int]
      val out = Stream
        .emits(1 to count)
        .evalMap(i => if (i == 1) Task.pure(i) else seen(i - 1).map(_ => i))
        .every(10.millis) { i =>
          checks.add(i)
          seen(i).success(())
          Task.unit
        }
        .toList
        .sync()
      out should be((1 to count).toList)
      val sampled = checks.toArray.toList.map(_.asInstanceOf[Int])
      sampled.distinct.take(count - 1) should be((1 until count).toList)
      sampled should be(sampled.sorted)
      sampled.forall(i => i >= 1 && i <= count) should be(true)
    }
    "close underlying InputStream in fromInputStream" in {
      var closed = false
      val is = new java.io.ByteArrayInputStream("abc".getBytes("UTF-8")) {
        override def close(): Unit = {
          closed = true
          super.close()
        }
      }
      val out = Stream.fromInputStream(Task.pure(is)).toList.sync()
      out.map(_.toChar).mkString shouldEqual "abc"
      closed shouldBe true
    }
    "write a String to a File via byte stream" in {
      val stream = Stream.emits("Hello, World!".getBytes("UTF-8").toList)
      val file = new File("test.txt")
      val bytes = stream.toFile(file).sync()
      bytes should be(13)
      Files.readString(file.toPath) should be("Hello, World!")
      file.delete()
    }
  }
}
