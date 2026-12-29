import asyncio
import struct
import unittest
import zlib

from airslice_beacon import upgrade


def with_crc(body: bytes) -> bytes:
    return body + struct.pack("<I", ~zlib.crc32(body, 0xFFFFFFFF) & 0xFFFFFFFF)


GOOD = with_crc(bytes(range(256)) * 64)
RESPONSES = {
    "/good": b"HTTP/1.1 200 OK\r\nContent-Length: %d\r\n\r\n" % len(GOOD) + GOOD,
    "/bad": b"HTTP/1.1 200 OK\r\nContent-Length: 64\r\n\r\n" + bytes(range(64)),
    "/missing": b"HTTP/1.1 404 Not Found\r\nContent-Length: 10\r\n\r\nnot found\n",
    "/nolength": b"HTTP/1.1 200 OK\r\nConnection: close\r\n\r\nabc",
}


class Download(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        async def serve(reader, writer):
            request = await reader.readuntil(b"\r\n\r\n")
            writer.write(RESPONSES[request.split()[1].decode()])
            await writer.drain()
            writer.close()

        self.server = await asyncio.start_server(serve, "127.0.0.1", 0)
        self.base = "http://127.0.0.1:%d" % self.server.sockets[0].getsockname()[1]
        self.steps = []

    async def asyncTearDown(self):
        self.server.close()

    async def progress(self, percent):
        self.steps.append(percent)

    async def code(self, url):
        with self.assertRaises(upgrade.Failed) as caught:
            await upgrade.download(url, self.progress, rate=1e9)
        return caught.exception.code

    async def test_good_image_with_the_recorded_progress_steps(self):
        self.assertEqual(await upgrade.download(self.base + "/good", self.progress, rate=1e9), GOOD)
        self.assertEqual(self.steps, [1, *range(5, 100, 5)])

    async def test_recorded_error_codes(self):
        self.assertEqual(await self.code("notaurl"), 0xFE)
        self.assertEqual(await self.code("http://127.0.0.1:1/x"), 0xFC)
        self.assertEqual(await self.code(self.base + "/missing"), 0xFA)
        self.assertEqual(await self.code(self.base + "/bad"), 0xFA)
        self.assertEqual(await self.code(self.base + "/nolength"), 0xFB)

    async def test_only_the_local_network(self):
        self.assertEqual(await self.code("http://8.8.8.8/x"), 0xFC)


if __name__ == "__main__":
    unittest.main()
