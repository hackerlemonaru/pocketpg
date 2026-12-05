package in.pocketpg;

/**
 * Pinned runtime downloads, generated from the live Termux repository index by
 * tools/genmanifest.py — do not hand-edit. Every entry carries the SHA-256 the
 * repository index publishes, and the installer refuses any byte that does not
 * match.
 *
 * PostgreSQL 18.7 is what the Termux repository currently ships. The app
 * records the major version it installed and refuses to open a cluster whose
 * PG_VERSION differs from it (see Engine.ensureCluster).
 */
final class DownloadManifest {
    static final String TERMUX_BASE = "https://packages.termux.dev/apt/termux-main/";
    static final String POSTGRES_VERSION = "18.7";
    static final String POSTGRES_MAJOR = "18";
    static final String CLOUDFLARED_AMD64 = "https://github.com/cloudflare/cloudflared/releases/download/2026.11.2/cloudflared-linux-amd64";
    static final String CLOUDFLARED_AMD64_SHA = "56f13335143ec0e22772963290683a84a04114a35ec64cbc794a4d39ff9bb8cf";
    static final String CLOUDFLARED_ARM64 = "https://github.com/cloudflare/cloudflared/releases/download/2026.11.2/cloudflared-linux-arm64";
    static final String CLOUDFLARED_ARM64_SHA = "04a7b7f08bce85d56b26ffe1fdbfbb21a074495a363d16f0783c40e25b5c5281";

    static final String BOOTSTRAP_X86_64 = "https://github.com/termux/termux-packages/releases/download/bootstrap-2026.11.29-r1+apt.android-7/bootstrap-x86_64.zip";
    static final String BOOTSTRAP_X86_64_SHA = "b7ac20e2076d36fb286f4f19ac2a9404bf9f9eb4395293f4c9c16cc0a8eb7096";
    static final String[][] DEBS_X86_64 = {
        {"ca-certificates", "https://packages.termux.dev/apt/termux-main/pool/main/c/ca-certificates/ca-certificates_1%3A2026.12.03_all.deb", "88f0589eed0543064cf74b3c327e5dfe17a83dd00081e285c778872fddce7540", "1:2026.12.03"},
        {"libandroid-execinfo", "https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-execinfo/libandroid-execinfo_0.1-3_x86_64.deb", "348582b47b4b6dec8c13147437d8bd93d029239bc95f30635074cad08efb6220", "0.1-3"},
        {"libandroid-glob", "https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-glob/libandroid-glob_0.6-3_x86_64.deb", "33b5d2ce934e89d50363e7ea267cea697da937d14de9fcea78cc7271956ef86e", "0.6-3"},
        {"libandroid-posix-semaphore", "https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-posix-semaphore/libandroid-posix-semaphore_0.1-4_x86_64.deb", "4bde3f8bc00fa59761544593f0606a05e4b449801f1c79038c42ce66988d0eb0", "0.1-4"},
        {"libandroid-shmem", "https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-shmem/libandroid-shmem_0.7_x86_64.deb", "ffa9e4c87467b158b148d0ff92dda796aa038276c2075af3269cdcdb06f25797", "0.7"},
        {"libandroid-support", "https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-support/libandroid-support_29-1_x86_64.deb", "665900760c05959ec076082a0941f05bd452f301e5a70bdfa7383fd3404d44d5", "29-1"},
        {"libc++", "https://packages.termux.dev/apt/termux-main/pool/main/libc/libc++/libc++_30_x86_64.deb", "c9bcd9a8067a19c9c0e4893a72d314a2e37d6b67ce8dd05c67b9bbacad044b4f", "30"},
        {"libiconv", "https://packages.termux.dev/apt/termux-main/pool/main/libi/libiconv/libiconv_1.19.1_x86_64.deb", "3eb0c454676ad24d26c79601721b2eb3f9485c611ad0179fb86b17229344f46d", "1.19.1"},
        {"libicu", "https://packages.termux.dev/apt/termux-main/pool/main/libi/libicu/libicu_79.1_x86_64.deb", "541410d7b425ebde5d4027c86218081925b15dc1e5cffaa45449bdc4b2256251", "79.1"},
        {"libpq", "https://packages.termux.dev/apt/termux-main/pool/main/libp/libpq/libpq_18.7_x86_64.deb", "af9ee5ec7470de8a45c7a776b3a66697ba3b5bcba8698e063283a695d7e4a279", "18.7"},
        {"libuuid", "https://packages.termux.dev/apt/termux-main/pool/main/libu/libuuid/libuuid_2.42.4_x86_64.deb", "0eed64e2cb1cb22e214e29e25c73e278a48b216042884253dc29896027a7c3d8", "2.42.4"},
        {"libxml2", "https://packages.termux.dev/apt/termux-main/pool/main/libx/libxml2/libxml2_2.15.4-1_x86_64.deb", "b25b5b18185b4d9f61fc63d2d8ec11fadb5755b42e01c6afef9f5ad2abd6fb78", "2.15.4-1"},
        {"ncurses", "https://packages.termux.dev/apt/termux-main/pool/main/n/ncurses/ncurses_6.6.20260307+really6.5.20250830_x86_64.deb", "3f30f53c6a41c8450d146d4d42611a44be6ba0a8de1e8bb4dc903109a5fc3ff1", "6.6.20260307+really6.5.20250830"},
        {"openssl", "https://packages.termux.dev/apt/termux-main/pool/main/o/openssl/openssl_1%3A3.6.5_x86_64.deb", "540f144592d23d35672976e175ede1b5d8cf464f153f646df5d4e6dcd8491a15", "1:3.6.5"},
        {"postgresql", "https://packages.termux.dev/apt/termux-main/pool/main/p/postgresql/postgresql_18.7_x86_64.deb", "02f92c9f6351a0a7fcce2c95f3aa3c9472d7618ed2a0f66ea89ccb64b56052d4", "18.7"},
        {"readline", "https://packages.termux.dev/apt/termux-main/pool/main/r/readline/readline_8.3.6_x86_64.deb", "e9684798d13ede05f785315f68d3ff739563db2abef0e73db4dc9b8e17ded368", "8.3.6"},
        {"zlib", "https://packages.termux.dev/apt/termux-main/pool/main/z/zlib/zlib_1.4_x86_64.deb", "55ab8f16e492d6ed03c2e2bf701af52cf54a313442dd7adedd3d6f3e3eba2e4f", "1.4"},
    };

    static final String BOOTSTRAP_AARCH64 = "https://github.com/termux/termux-packages/releases/download/bootstrap-2026.11.29-r1+apt.android-7/bootstrap-aarch64.zip";
    static final String BOOTSTRAP_AARCH64_SHA = "a8f258ab7f34d004c58d82c816040c8829e274ca1d22bcb2dec4b0beaade5be1";
    static final String[][] DEBS_AARCH64 = {
        {"ca-certificates", "https://packages.termux.dev/apt/termux-main/pool/main/c/ca-certificates/ca-certificates_1%3A2026.12.03_all.deb", "88f0589eed0543064cf74b3c327e5dfe17a83dd00081e285c778872fddce7540", "1:2026.12.03"},
        {"libandroid-execinfo", "https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-execinfo/libandroid-execinfo_0.1-3_aarch64.deb", "725dd2c6da7fc96e860fcc928e18aa9fb0e85e0bdcaf4f8ce0f0654ca6860fc2", "0.1-3"},
        {"libandroid-glob", "https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-glob/libandroid-glob_0.6-3_aarch64.deb", "2276ae8adedf0db76c2f4ffc94cc4cceb2f4f5d78e021b54e2e046d1233e7826", "0.6-3"},
        {"libandroid-posix-semaphore", "https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-posix-semaphore/libandroid-posix-semaphore_0.1-4_aarch64.deb", "0efa8677a0166315ba4e685863712eba0ca0a1732827492f38226e2723730c7a", "0.1-4"},
        {"libandroid-shmem", "https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-shmem/libandroid-shmem_0.7_aarch64.deb", "0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6", "0.7"},
        {"libandroid-support", "https://packages.termux.dev/apt/termux-main/pool/main/liba/libandroid-support/libandroid-support_29-1_aarch64.deb", "f2f145d6135ad4843ac9670153be3e3944dc1e6f1736d46d2306c28f2b86f517", "29-1"},
        {"libc++", "https://packages.termux.dev/apt/termux-main/pool/main/libc/libc++/libc++_30_aarch64.deb", "53d0b84a7ba7459024257cb94d5b136fe13ef858567f65a8064b35950799f2ca", "30"},
        {"libiconv", "https://packages.termux.dev/apt/termux-main/pool/main/libi/libiconv/libiconv_1.19.1_aarch64.deb", "a1c6323eff4f660e16ae6f5832356444b3269c19a4f61146355a49e7c4be5ed1", "1.19.1"},
        {"libicu", "https://packages.termux.dev/apt/termux-main/pool/main/libi/libicu/libicu_79.1_aarch64.deb", "83c980a010e957738e3567127801d66a1b9bd7e404a4fda98788048ee57d606c", "79.1"},
        {"libpq", "https://packages.termux.dev/apt/termux-main/pool/main/libp/libpq/libpq_18.7_aarch64.deb", "bfd8d971805c07954a65fd33273641cbd47bd23c197b5269e1b4dd9d2559999f", "18.7"},
        {"libuuid", "https://packages.termux.dev/apt/termux-main/pool/main/libu/libuuid/libuuid_2.42.4_aarch64.deb", "ecbaab0afd7f4c2c84d687c8e4ba46794d71001866efc261a7015f663eec4e85", "2.42.4"},
        {"libxml2", "https://packages.termux.dev/apt/termux-main/pool/main/libx/libxml2/libxml2_2.15.4-1_aarch64.deb", "d315861bbcf716cfb088f53cddab9fb6a96430cc66769f79774cc69c2f53bcff", "2.15.4-1"},
        {"ncurses", "https://packages.termux.dev/apt/termux-main/pool/main/n/ncurses/ncurses_6.6.20260307+really6.5.20250830_aarch64.deb", "f44bbfdc3d42ec0217bffa978309390e59cea5a48a9a83226d4a496c42ad0b99", "6.6.20260307+really6.5.20250830"},
        {"openssl", "https://packages.termux.dev/apt/termux-main/pool/main/o/openssl/openssl_1%3A3.6.5_aarch64.deb", "a2fb7856875e63ef6b90442752e05974813372c3ca86d2513a78ea43c67a0f8b", "1:3.6.5"},
        {"postgresql", "https://packages.termux.dev/apt/termux-main/pool/main/p/postgresql/postgresql_18.7_aarch64.deb", "3f7c40878e2bc197736099d8e0a69508169485a37cda7a6b668127197b7415b6", "18.7"},
        {"readline", "https://packages.termux.dev/apt/termux-main/pool/main/r/readline/readline_8.3.6_aarch64.deb", "616cc73009bc0223f61caed8dd09455714455aa5ea5e180126e2f69c4c775136", "8.3.6"},
        {"zlib", "https://packages.termux.dev/apt/termux-main/pool/main/z/zlib/zlib_1.4_aarch64.deb", "e3027565ae50bcd8ba5113c988b589754ae192c9cc3e6afbe3e4ed7c06b2598e", "1.4"},
    };

    private DownloadManifest() {}
}
