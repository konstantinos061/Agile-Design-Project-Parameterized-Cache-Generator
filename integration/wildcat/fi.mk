# Fault-injection targets. Add this line at the end of integration/wildcat/Makefile:
#   include fi.mk
FI_RISCV ?= riscv64-unknown-elf-
FI_RUNS  ?= 100
FI_EXP   ?= A,B,C
FI_POLICY ?= all
FI_CSV   ?= build/fi/results.csv
FI_ENV    = FI_EXP=$(FI_EXP) FI_POLICY=$(FI_POLICY)
# Verilator 5.020 (Ubuntu 24.04) uses precompiled headers in a way that clashes with chiseltest:
# "fatal error: V...__pch.h.slow: No such file or directory". Leaving them out solves it.
FI_SBT    = MAKEFLAGS="VK_PCH_I_FAST= VK_PCH_I_SLOW=" sbt

.PHONY: fi-apps fi-golden fi-driver campaign campaign-quick plots

fi-apps: build/fi/prefix.out build/fi/list.out

build/fi/%.out: asm/bench/%.s
	mkdir -p build/fi
	$(FI_RISCV)as -march=rv32i -mabi=ilp32 $< -o build/fi/$*.o
	$(FI_RISCV)ld -m elf32lriscv -Ttext 0 build/fi/$*.o -o $@

fi-golden: fi-apps
	$(FI_SBT) "testOnly wildcat.pipeline.GoldenRunSpec"

fi-driver: fi-apps
	$(FI_SBT) "testOnly wildcat.pipeline.FaultDriverSpec"

# 3 runs per point, to check that everything works. Starts with an empty file every time.
campaign-quick: fi-apps
	rm -f build/fi/quick.csv
	$(FI_ENV) FI_RUNS=3 FI_CSV=build/fi/quick.csv $(FI_SBT) "testOnly wildcat.pipeline.FaultCampaignSpec"

# The real thing. Stop it whenever you like: the next start continues where it stopped.
campaign: fi-apps
	$(FI_ENV) FI_RUNS=$(FI_RUNS) FI_CSV=$(FI_CSV) $(FI_SBT) "testOnly wildcat.pipeline.FaultCampaignSpec"

plots:
	python3 plot_campaign.py $(FI_CSV)
