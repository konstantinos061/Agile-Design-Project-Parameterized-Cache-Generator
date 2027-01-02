# list: walk a linked list twice, updating every node, and report a signature.
# 1024 nodes of 8 bytes (next pointer, value) = 8 KiB of data in a 4 KiB cache.
# The addresses themselves are stored in the cache, so a flipped bit can send the CPU to a wrong
# place. That gives hangs, which prefix.s cannot give because it keeps its addresses in registers.
# Expected signature: Benchmarks.list in Benchmarks.scala (keep the constants equal).
    .equ    BYTES, 8192         # 1024 nodes * 8
    .equ    HOP, 1640           # 205 nodes further, visits every node once per lap

    li      x6, BYTES
    li      x10, 0x9E3779B9
    li      x15, BYTES-1        # mask to wrap around

    li      x7, 0               # 1. build: node i -> node (i + 205) mod 1024
    li      x8, 0
build:
    addi    x9, x7, HOP
    and     x9, x9, x15
    sw      x9, 0(x7)           # next pointer
    add     x8, x8, x10
    sw      x8, 4(x7)           # value
    addi    x7, x7, 8
    bne     x7, x6, build

    li      x16, 0xE6546B64     # signature constant
    li      x11, 0              # 2. walk: signature over all values, value = value + 1
    li      x14, 2              # laps
    li      x7, 0
walk:
    lw      x9, 4(x7)
    xor     x11, x11, x9        # mix one value into the signature (as in MurmurHash3)
    slli    x12, x11, 13
    srli    x13, x11, 19
    or      x11, x12, x13       # rotate left by 13
    slli    x12, x11, 2
    add     x11, x11, x12       # times 5
    add     x11, x11, x16       # plus a constant
    addi    x9, x9, 1
    sw      x9, 4(x7)
    lw      x7, 0(x7)           # follow the pointer
    bne     x7, x0, walk        # back at node 0 = one lap done
    addi    x14, x14, -1
    bne     x14, x0, walk

    li      x4, 0xF0020000      # 3. report
    sw      x11, 0(x4)          # signature
    sw      x11, 4(x4)          # done
halt:
    j       halt
