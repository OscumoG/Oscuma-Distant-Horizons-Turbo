#!/usr/bin/env python3
import importlib.util
import lzma
import pathlib
import sqlite3
import tempfile
import unittest

spec=importlib.util.spec_from_file_location("marker_probe",pathlib.Path(__file__).with_name("marker_probe.py"))
probe=importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)


class LiveProbeTest(unittest.TestCase):
    def test_exact_row_marker_and_changed_data(self):
        with tempfile.TemporaryDirectory() as directory:
            root=pathlib.Path(directory)
            db=root/"TestWorld"/"DistantHorizons.sqlite"
            db.parent.mkdir()
            with sqlite3.connect(db) as c:
                c.execute("CREATE TABLE FullData(DetailLevel INT,PosX INT,PosZ INT,CompressionMode INT,Mapping BLOB,Data BLOB)")
                c.execute("INSERT INTO FullData VALUES(0,-3,4,3,?,?)",(lzma.compress(b"minecraft:stone"),lzma.compress(b"old")))
                c.execute("INSERT INTO FullData VALUES(0,-2,4,3,?,?)",(lzma.compress(b"minecraft:diamond_block"),lzma.compress(b"unrelated")))
            first=probe.row(root,"TestWorld",-3,4)
            self.assertFalse(first["marker"])
            with sqlite3.connect(db) as c:
                c.execute("UPDATE FullData SET Mapping=?,Data=? WHERE PosX=-3",(lzma.compress(b"minecraft:diamond_block"),lzma.compress(b"new")))
            second=probe.row(root,"TestWorld",-3,4)
            self.assertTrue(second["marker"])
            self.assertNotEqual(first["data_sha256"],second["data_sha256"])

    def test_previous_response_is_not_counted_after_lf_cutoff(self):
        packed=6|((-3&0xFFFFFFF)<<8)|(4<<36)
        prefix="\rprogress 1\rprogress 2\r\n"
        prefix+=f"Sending message: FullDataSourceRequestMessage{{futureId=9, levelName=TestWorld, sectionPos={packed}}}\n"
        prefix+="\rReceived message: FullDataSourceResponseMessage{futureId=9, payload=FullDataPayload{}}\n"
        server="TURBO_LIVE_UPDATE level=TestWorld detail=6 x=-3 z=4 buffer=87 fullyReal=false\n"
        push="\rReceived message: [FullDataPartialUpdateMessage{levelName=TestWorld, payload=FullDataPayload{dtoBufferId=87}}]\n"
        cutoff=prefix.count("\n")+1
        evidence=probe.proof(prefix+push,server,"TestWorld",-3,4,cutoff,1)
        self.assertEqual(0,evidence["ordinary_target_responses"])
        self.assertEqual([87],evidence["received_pushes"])
        self.assertEqual(1,probe.proof(prefix+push+
            "Received message: FullDataSourceResponseMessage{futureId=9, payload=FullDataPayload{}}\n",
            server,"TestWorld",-3,4,cutoff,1)["ordinary_target_responses"])

    def test_correlates_push_and_detects_ordinary_response(self):
        server="TURBO_LIVE_UPDATE level=TestWorld detail=6 x=-3 z=4 buffer=87 fullyReal=false\n"
        client="Received message: [FullDataPartialUpdateMessage{levelName=TestWorld, payload=FullDataPayload{dtoBufferId=87}}]\n"
        evidence=probe.proof(client,server,"TestWorld",-3,4,1,1)
        self.assertEqual([87],evidence["received_pushes"])
        self.assertFalse(probe.proof(client,server,"TestWorld",-2,4,1,1)["received_pushes"])
        self.assertFalse(probe.proof(client.replace("87","88"),server,"TestWorld",-3,4,1,1)["received_pushes"])
        packed=6|((-3&0xFFFFFFF)<<8)|(4<<36)
        client+=f"Sending message: FullDataSourceRequestMessage{{futureId=9, levelName=TestWorld, sectionPos={packed}}}\n"
        client+="Received message: FullDataSourceResponseMessage{futureId=9, payload=FullDataPayload{}}\n"
        self.assertEqual(1,probe.proof(client,server,"TestWorld",-3,4,1,1)["ordinary_target_responses"])


if __name__=="__main__":
    unittest.main()
