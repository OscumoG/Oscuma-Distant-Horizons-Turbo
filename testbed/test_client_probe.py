#!/usr/bin/env python3
"""Regression tests for the end-to-end test's evidence checks, without Minecraft."""
import importlib.util
import lzma
import pathlib
import sqlite3
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True
spec = importlib.util.spec_from_file_location("client_probe", pathlib.Path(__file__).with_name("client_probe.py"))
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)


def packed(detail, x, z):
    value = detail | ((x & 0xFFFFFFF) << 8) | ((z & 0xFFFFFFF) << 36)
    return value - (1 << 64) if value >= 1 << 63 else value


def request(tracker, detail=6, x=3, z=4):
    return f"Sending message: [FullDataSourceRequestMessage{{futureId={tracker}, levelName=TestWorld, sectionPos={packed(detail, x, z)}, clientTimestamp=null}}].\n"


def response(tracker):
    return f"Received message: [FullDataSourceResponseMessage{{futureId={tracker}, payload=FullDataPayload{{dtoBufferId=87, dtoBuffer=null, beaconBeams=[]}}}}].\n"


class ClientProbeTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self.temporary.name)
        self.database = self.root / "Distant_Horizons_server_data" / "localhost" / "TestWorld" / "DistantHorizons.sqlite"
        self.database.parent.mkdir(parents=True)
        self.log = self.root / "client.out"
        with sqlite3.connect(self.database) as connection:
            connection.execute("CREATE TABLE FullData(DetailLevel INT, PosX INT, PosZ INT, CompressionMode INT, Mapping BLOB)")
            connection.execute("INSERT INTO FullData VALUES(0,3,4,3,?)", (lzma.compress(b"dhtest:test_biome_DH-BSW_minecraft:stone"),))

    def tearDown(self):
        self.temporary.cleanup()

    def inspect(self, text):
        self.log.write_text(text)
        return probe.inspect(self.root, self.log, "TestWorld", "dhtest:test_biome", 1, 0, 0)

    def test_correlates_original_client_response_and_persisted_far_row(self):
        result = self.inspect(request(123) + response(123))
        self.assertEqual((1, 1, 1), (result["responses"], result["far_rows"], result["biome_matches"]))
        self.assertFalse(result["database_errors"])

    def test_unrelated_response_cannot_validate_local_vanilla_rows(self):
        result = self.inspect(request(123) + response(999))
        self.assertEqual(0, result["responses"])
        self.assertEqual(0, result["far_rows"])

    def test_requires_the_requested_position_in_client_database(self):
        result = self.inspect(request(123, x=5) + response(123))
        self.assertEqual(1, result["responses"])
        self.assertEqual(0, result["matching_client_rows"])

    def test_observes_split_rejection_followed_by_child_request(self):
        log = request(1, detail=7, x=1, z=2)
        log += "Received message: [ExceptionMessage{futureId=1, exception=com.seibel.distanthorizons.core.network.exceptions.SectionRequiresSplittingException: Only detail level 6 is supported}].\n"
        result = self.inspect(log + request(2) + response(2))
        self.assertEqual(1, result["split_rejections"])
        self.assertEqual(1, result["split_child_requests"])
        self.assertEqual((6, -17, -23), probe.coordinates(packed(6, -17, -23)))

    def test_cutoff_matches_shell_lf_count_with_progress_carriage_returns(self):
        prefix = "\rprogress 1\rprogress 2\r\n" + request(123) + response(123)
        self.log.write_bytes((prefix + request(456) + response(456)).encode())
        cutoff = prefix.count("\n") + 1
        report = probe.inspect(self.root, self.log, "TestWorld", "dhtest:test_biome", cutoff, 0, 0)
        self.assertEqual(1, report["requests"])
        self.assertEqual(1, report["responses"])
        self.assertEqual(1, report["far_rows"])

    def test_codec_errors_are_preserved_as_failures(self):
        result = self.inspect(request(123) + response(123) + "Unexpected error while fetching full data source\n")
        self.assertEqual(1, len(result["codec_errors"]))

    def test_coarse_response_requires_the_corresponding_coarse_database_row(self):
        # A leaf row at the same numeric coordinates is not evidence for a coarse response.
        result = self.inspect(request(123, detail=7) + response(123))
        self.assertEqual([7], result["received_detail_levels"])
        self.assertEqual([], result["validated_detail_levels"])
        with sqlite3.connect(self.database) as connection:
            connection.execute("UPDATE FullData SET DetailLevel=1")
        result = self.inspect(request(123, detail=7) + response(123))
        self.assertEqual([7], result["validated_detail_levels"])
        self.assertEqual([dict(detail=7, x=3, z=4)], result["matching_sections"])

    def test_coarse_footprint_must_not_overlap_near_vanilla_chunks(self):
        with sqlite3.connect(self.database) as connection:
            connection.execute("UPDATE FullData SET DetailLevel=2, PosX=0, PosZ=0")
        result = self.inspect(request(123, detail=8, x=0, z=0) + response(123))
        self.assertEqual(1, result["matching_client_rows"])
        self.assertEqual(0, result["far_rows"])
        self.assertEqual([], result["validated_detail_levels"])
        self.assertEqual(129, probe.distance_from_section(7, -2, 0, 0, 0))
        self.assertEqual(1, probe.distance_from_section(7, -1, 0, 0, 0))
        self.assertEqual(128, probe.distance_from_section(7, 9, 0, 16, 0))


if __name__ == "__main__":
    unittest.main()
