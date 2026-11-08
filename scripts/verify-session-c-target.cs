using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;

public static class VerifySessionCTarget
{
    private static readonly ConcurrentDictionary<string, int> Hits =
        new ConcurrentDictionary<string, int>();
    private static readonly ConcurrentDictionary<string, int> FlakyCalls =
        new ConcurrentDictionary<string, int>();
    private static TcpListener listener;
    private static Thread acceptThread;
    private static volatile bool stopping;
    private static ManualResetEvent stopEvent = new ManualResetEvent(false);

    public static void Start(int port)
    {
        Hits.Clear();
        FlakyCalls.Clear();
        stopping = false;
        stopEvent = new ManualResetEvent(false);
        listener = new TcpListener(IPAddress.Loopback, port);
        listener.Start();
        acceptThread = new Thread(AcceptLoop);
        acceptThread.IsBackground = true;
        acceptThread.Start();
    }

    public static void Stop()
    {
        stopping = true;
        stopEvent.Set();
        try { if (listener != null) listener.Stop(); } catch { }
        try { if (acceptThread != null) acceptThread.Join(1000); } catch { }
    }

    public static int HitCount(string key)
    {
        if (key == null) return 0;
        int value;
        return Hits.TryGetValue(key, out value) ? value : 0;
    }

    public static int TotalHits
    {
        get
        {
            int total = 0;
            foreach (KeyValuePair<string, int> pair in Hits)
            {
                total += pair.Value;
            }
            return total;
        }
    }

    private static void AcceptLoop()
    {
        while (!stopping)
        {
            try
            {
                TcpClient client = listener.AcceptTcpClient();
                ThreadPool.QueueUserWorkItem(
                    delegate(object state) { Handle((TcpClient)state); }, client);
            }
            catch (SocketException)
            {
                if (stopping) return;
            }
            catch (ObjectDisposedException)
            {
                return;
            }
        }
    }

    private static void Handle(TcpClient client)
    {
        try
        {
            using (client)
            {
                client.ReceiveTimeout = 5000;
                NetworkStream stream = client.GetStream();
                string requestLine = ReadLine(stream);
                if (requestLine == null) return;
                string[] parts = requestLine.Split(' ');
                string path = parts.Length > 1 ? parts[1] : "/";
                Dictionary<string, string> headers =
                    new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
                string line;
                while ((line = ReadLine(stream)) != null && line.Length > 0)
                {
                    int colon = line.IndexOf(':');
                    if (colon > 0)
                    {
                        headers[line.Substring(0, colon).Trim()] =
                            line.Substring(colon + 1).Trim();
                    }
                }
                string contentLengthHeader;
                int contentLength = 0;
                if (headers.TryGetValue("Content-Length", out contentLengthHeader))
                {
                    int.TryParse(contentLengthHeader, out contentLength);
                }
                if (contentLength > 0)
                {
                    byte[] bodyBuffer = new byte[contentLength];
                    int read = 0;
                    while (read < contentLength)
                    {
                        int chunk = stream.Read(bodyBuffer, read, contentLength - read);
                        if (chunk <= 0) break;
                        read += chunk;
                    }
                }

                string key;
                if (!headers.TryGetValue("Idempotency-Key", out key)) key = "(none)";
                Hits.AddOrUpdate(key, 1, delegate(string k, int v) { return v + 1; });

                int queryIndex = path.IndexOf('?');
                if (queryIndex >= 0) path = path.Substring(0, queryIndex);

                int status = 200;
                string responseBody = "ok";
                if (path == "/fail500")
                {
                    status = 500;
                    responseBody = "always failing";
                }
                else if (path == "/flaky")
                {
                    int call = FlakyCalls.AddOrUpdate(
                        key, 1, delegate(string k, int v) { return v + 1; });
                    if (call <= 2)
                    {
                        status = 500;
                        responseBody = "failed call " + call;
                    }
                    else
                    {
                        responseBody = "succeeded on call " + call;
                    }
                }
                else if (path == "/hang")
                {
                    stopEvent.WaitOne(120000);
                    responseBody = "late response";
                }

                byte[] response = Encoding.UTF8.GetBytes(responseBody);
                StringBuilder builder = new StringBuilder();
                builder.Append("HTTP/1.1 ").Append(status).Append(status == 200 ? " OK" : " ERROR").Append("\r\n");
                builder.Append("Content-Type: text/plain\r\n");
                builder.Append("Content-Length: ").Append(response.Length).Append("\r\n");
                builder.Append("Connection: close\r\n\r\n");
                byte[] headerBytes = Encoding.ASCII.GetBytes(builder.ToString());
                stream.Write(headerBytes, 0, headerBytes.Length);
                stream.Write(response, 0, response.Length);
                stream.Flush();
            }
        }
        catch
        {
            // Worker timeouts and shutdown close client sockets; ignore them.
        }
    }

    private static string ReadLine(NetworkStream stream)
    {
        MemoryStream buffer = new MemoryStream();
        while (true)
        {
            int b = stream.ReadByte();
            if (b < 0) return null;
            if (b == '\n')
            {
                byte[] bytes = buffer.ToArray();
                int length = bytes.Length;
                if (length > 0 && bytes[length - 1] == '\r') length--;
                return Encoding.ASCII.GetString(bytes, 0, length);
            }
            buffer.WriteByte((byte)b);
        }
    }
}
