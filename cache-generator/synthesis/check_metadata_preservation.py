"""Check the Yosys preservation recipe on intentional duplicate state flops."""

import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


@unittest.skipUnless(shutil.which("yosys"), "Yosys is optional and is not installed")
class MetadataPreservationTest(unittest.TestCase):
    def test_independent_state_copies_and_checker_survive_optimization(self):
        recipe = Path(__file__).with_name("preserve-metadata.ys").resolve()
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            rtl = root / "pair.v"
            netlist = root / "pair.json"
            rtl.write_text("""
module state_pair(input clk, reset, d, output mismatch);
  reg validBits_0_0, validParity_0_0, dirtyBits_0_0, dirtyParity_0_0;
  always @(posedge clk) begin
    if (reset) begin
      validBits_0_0 <= 0; validParity_0_0 <= 0;
      dirtyBits_0_0 <= 0; dirtyParity_0_0 <= 0;
    end else begin
      validBits_0_0 <= d; validParity_0_0 <= d;
      dirtyBits_0_0 <= d; dirtyParity_0_0 <= d;
    end
  end
  assign mismatch = (validBits_0_0 ^ validParity_0_0) |
                    (dirtyBits_0_0 ^ dirtyParity_0_0);
endmodule
""", encoding="utf-8")
            script = (f'read_verilog "{rtl}"; proc; script preserve-metadata.ys; '
                      f'opt; write_json "{netlist}"')
            result = subprocess.run(["yosys", "-Q", "-T", "-p", script],
                                    capture_output=True, text=True, check=False, cwd=recipe.parent)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            module = json.loads(netlist.read_text())["modules"]["state_pair"]
            names = module["netnames"]
            bits = [names[name]["bits"][0] for name in
                    ("validBits_0_0", "validParity_0_0", "dirtyBits_0_0", "dirtyParity_0_0")]
            self.assertEqual(len(set(bits)), 4, "storage copies were aliased")
            self.assertTrue(all(isinstance(bit, int) for bit in bits))
            self.assertIsInstance(module["ports"]["mismatch"]["bits"][0], int,
                                  "the mismatch checker was folded to a constant")


if __name__ == "__main__":
    unittest.main(verbosity=2)
