package cache

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.security.MessageDigest

/** Host-side JSON description of implemented injection targets; no hardware logic. */
object FaultManifest {
  val schemaVersion = 4
  val faultModel = "single_stored_bit_upset"

  def json(cfg: CacheConfig): String = {
    // All string values below come from fixed identifiers/sealed configuration
    // choices. Seeds are decimal strings so JSON consumers can preserve precision.
    val targets = cfg.faultTargets.map { target =>
      s"""    {"name": "${target.name}", "code": ${target.code}, "bitWidth": ${target.bitWidth}, "physicalBits": ${BigInt(cfg.numSets) * cfg.numWays * target.bitWidth}}"""
    }.mkString(",\n")
    val injectorInterface = if (cfg.faultInjection) "four_region_hook"
      else if (cfg.enableFaultInjection) "command_response" else "none"
    val injectableCodes = (if (cfg.faultInjection) Seq(0, 1, 2) ++ (if (cfg.isWriteBack) Seq(3) else Seq.empty)
      else if (cfg.enableFaultInjection) cfg.storageTargets.map(_.code) else Seq.empty).mkString(",")
    val unsigned = s"""{
  "schemaVersion": $schemaVersion,
  "faultModel": "$faultModel",
  "injectorInterface": "$injectorInterface",
  "injectableTargetCodes": [$injectableCodes],
  "cache": {
    "capacityBytes": ${cfg.capacityBytes},
    "addrWidth": ${cfg.addrWidth},
    "lineBytes": ${cfg.lineBytes},
    "wordBytes": ${cfg.wordBytes},
    "memBeatBytes": ${cfg.memBeatBytes},
    "writePolicy": "${cfg.writePolicy}",
    "numWays": ${cfg.numWays},
    "replacementPolicy": "${cfg.replacementPolicy}",
    "lfsrSeed": "${cfg.lfsrSeed}",
    "faultInjection": ${cfg.faultInjection},
    "enableFaultInjection": ${cfg.enableFaultInjection},
    "enableDataParity": ${cfg.enableDataParity},
    "enableMetadataParity": ${cfg.enableMetadataParity}
  },
  "numSets": ${cfg.numSets},
  "fieldWidths": {
    "structure": ${if (cfg.faultInjection) 2 else FaultStructure.width},
    "set": ${if (cfg.faultInjection) cfg.setBits else cfg.faultSetBits},
    "way": ${if (cfg.faultInjection) cfg.wayBits else cfg.faultWayBits},
    "bit": ${if (cfg.faultInjection) cfg.faultBitWidth else cfg.faultBitBits}
  },
  "bitNumbering": "lsb_zero; data bit 0 is the lsb of the lowest-addressed byte; dataParity bit i protects word i; metadata check-bit targets accept bit 0",
  "acceptance": "cache_idle_only",
  "commitEdgesAfterAcceptance": {"ram": ${if (cfg.faultInjection) 1 else 2}, "register": ${if (cfg.faultInjection) 0 else 2}},
  "targets": [
$targets
  ]
}
"""
    val digest = MessageDigest.getInstance("SHA-256").digest(unsigned.getBytes(UTF_8))
      .map(byte => f"${byte & 0xff}%02x").mkString
    // The ID hashes the exact UTF-8 document with this identifier line omitted.
    "{\n" + s"""  "manifestId": "sha256:$digest",
""" + unsigned.stripPrefix("{\n")
  }

  def write(cfg: CacheConfig, path: Path): Unit = {
    Option(path.toAbsolutePath.getParent).foreach(parent => Files.createDirectories(parent))
    Files.write(path, json(cfg).getBytes(UTF_8))
  }
}

/** Emit the development geometry or a selected capacity/line-size/way geometry.
  * Full configuration control is also available through FaultManifest.write.
  */
object GenerateFaultManifest extends App {
  require(args.length <= 4,
    "usage: cache.GenerateFaultManifest [output-file] [capacity-bytes] [line-bytes] [ways]")
  val cfg = CacheConfig(
    capacityBytes = if (args.length > 1) args(1).toInt else 64,
    lineBytes = if (args.length > 2) args(2).toInt else 16,
    numWays = if (args.length > 3) args(3).toInt else 2,
    enableFaultInjection = true
  )
  val path = Paths.get(if (args.nonEmpty) args(0) else "target/fault-injection/target-manifest.json")
  FaultManifest.write(cfg, path)
  println(s"Wrote fault target manifest to $path")
}
