import unittest
from platform_source import InvalidSource, Observation, json_bytes, observation
from platform_source_wire_v2 import observation_frame

class SourceFrameTest(unittest.TestCase):
    def test_duplicate_or_modified_observation_rejected(self):
        scope="REF-CSV-0123456789abcdef"
        obs=observation(scope,"r1","CSV",[dict(sku="A",name="Pen",quantity="1",description="ordinary")],[])
        source=obs.resources[0]
        for records in ([source,source],[dict(source,containerKey="other")]):
            with self.subTest(records=records):
                with self.assertRaises(InvalidSource):
                    observation_frame(Observation(scope,"r1",json_bytes(records)),"src","v1",1)
        self.assertTrue(observation_frame(obs,"src","v1",1))
