# prefix: fill an array, turn it into its running sum, report a signature.
# 6 KiB of data in a 4 KiB cache, so dirty lines really get evicted.
# Expected signature: Benchmarks.prefix in Benchmarks.scala (keep WORDS equal).
    .equ    WORDS, 1536

    li      x6, WORDS*4         # end address (array starts at 0)
    li      x10, 0x9E3779B9     # step between fill values

    li      x7, 0               # 1. fill: a[i] = (i+1) * step
    li      x8, 0
fill:
    add     x8, x8, x10
    sw      x8, 0(x7)
    addi    x7, x7, 4
    bne     x7, x6, fill

    li      x7, 0               # 2. work: a[i] = a[0] + ... + a[i]
    li      x8, 0
work:
    lw      x9, 0(x7)
    add     x8, x8, x9
    sw      x8, 0(x7)
    addi    x7, x7, 4
    bne     x7, x6, work

    li      x7, 0               # 3. signature over all values
    li      x16, 0xE6546B64     # signature constant
    li      x11, 0
sign:
    lw      x9, 0(x7)
    xor     x11, x11, x9        # mix one value into the signature (as in MurmurHash3)
    slli    x12, x11, 13
    srli    x13, x11, 19
    or      x11, x12, x13       # rotate left by 13
    slli    x12, x11, 2
    add     x11, x11, x12       # times 5
    add     x11, x11, x16       # plus a constant
    addi    x7, x7, 4
    bne     x7, x6, sign

    li      x4, 0xF0020000      # 4. report
    sw      x11, 0(x4)          # signature
    sw      x11, 4(x4)          # done
halt:
    j       halt
