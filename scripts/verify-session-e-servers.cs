using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;

public static class VerifySessionETarget
{
    private static TcpListener listener;
    private static Thread acceptThread;
    private static volatile bool stopping;
    private static ManualResetEvent stopEvent = new ManualResetEvent(false);

    public static void Start(int port)
    {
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
            catch (SocketException) { if (stopping) return; }
            catch (ObjectDisposedException) { return; }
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

                int queryIndex = path.IndexOf('?');
                if (queryIndex >= 0) path = path.Substring(0, queryIndex);
                int status = path == "/fail500" ? 500 : 200;
                string responseBody = path == "/fail500" ? "always failing" : "ok";
                WriteResponse(stream, status, "text/plain", responseBody);
            }
        }
        catch { }
    }

    private static void WriteResponse(
        NetworkStream stream, int status, string contentType, string body)
    {
        byte[] response = Encoding.UTF8.GetBytes(body);
        StringBuilder builder = new StringBuilder();
        builder.Append("HTTP/1.1 ").Append(status).Append(status == 200 ? " OK" : " ERROR").Append("\r\n");
        builder.Append("Content-Type: ").Append(contentType).Append("\r\n");
        builder.Append("Content-Length: ").Append(response.Length).Append("\r\n");
        builder.Append("Connection: close\r\n\r\n");
        byte[] headerBytes = Encoding.ASCII.GetBytes(builder.ToString());
        stream.Write(headerBytes, 0, headerBytes.Length);
        stream.Write(response, 0, response.Length);
        stream.Flush();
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

public static class VerifySessionEOllamaStub
{
    private const string DiagnosisText =
        "Likely cause: the target returned HTTP 500 on every attempt.\\n" +
        "Evidence from logs: each attempt recorded an HTTP 500 response.\\n" +
        "Suggested next step: check the target service and its error logs.";
    private static readonly ConcurrentQueue<string> Requests = new ConcurrentQueue<string>();
    private static TcpListener listener;
    private static Thread acceptThread;
    private static volatile bool stopping;

    public static void Start(int port)
    {
        string ignored;
        while (Requests.TryDequeue(out ignored)) { }
        stopping = false;
        listener = new TcpListener(IPAddress.Loopback, port);
        listener.Start();
        acceptThread = new Thread(AcceptLoop);
        acceptThread.IsBackground = true;
        acceptThread.Start();
    }

    public static void Stop()
    {
        stopping = true;
        try { if (listener != null) listener.Stop(); } catch { }
        try { if (acceptThread != null) acceptThread.Join(1000); } catch { }
    }

    public static int RequestCount
    {
        get { return Requests.Count; }
    }

    public static string LastRequest
    {
        get
        {
            string last = null;
            foreach (string request in Requests) last = request;
            return last ?? "";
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
            catch (SocketException) { if (stopping) return; }
            catch (ObjectDisposedException) { return; }
        }
    }

    private static void Handle(TcpClient client)
    {
        try
        {
            using (client)
            {
                client.ReceiveTimeout = 10000;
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
                string transferEncoding;
                string bodyText;
                if (headers.TryGetValue("Transfer-Encoding", out transferEncoding)
                    && transferEncoding.ToLowerInvariant().Contains("chunked"))
                {
                    bodyText = ReadChunkedBody(stream);
                }
                else
                {
                    string contentLengthHeader;
                    int contentLength = 0;
                    if (headers.TryGetValue("Content-Length", out contentLengthHeader))
                    {
                        int.TryParse(contentLengthHeader, out contentLength);
                    }
                    byte[] body = new byte[Math.Max(contentLength, 0)];
                    int read = 0;
                    while (read < contentLength)
                    {
                        int chunk = stream.Read(body, read, contentLength - read);
                        if (chunk <= 0) break;
                        read += chunk;
                    }
                    bodyText = Encoding.UTF8.GetString(body, 0, read);
                }

                int queryIndex = path.IndexOf('?');
                if (queryIndex >= 0) path = path.Substring(0, queryIndex);
                if (path == "/api/chat" && parts.Length > 0 && parts[0] == "POST")
                {
                    Requests.Enqueue(bodyText);
                    string response =
                        "{\"model\":\"stub-model\",\"created_at\":\"2026-12-24T00:00:00Z\"," +
                        "\"message\":{\"role\":\"assistant\",\"content\":\"" + DiagnosisText + "\"}," +
                        "\"done\":true,\"done_reason\":\"stop\"}";
                    WriteResponse(stream, 200, "application/json", response);
                }
                else
                {
                    WriteResponse(stream, 404, "application/json", "{\"error\":\"not found\"}");
                }
            }
        }
        catch { }
    }

    private static void WriteResponse(
        NetworkStream stream, int status, string contentType, string body)
    {
        byte[] response = Encoding.UTF8.GetBytes(body);
        StringBuilder builder = new StringBuilder();
        builder.Append("HTTP/1.1 ").Append(status).Append(status == 200 ? " OK" : " Not Found").Append("\r\n");
        builder.Append("Content-Type: ").Append(contentType).Append("\r\n");
        builder.Append("Content-Length: ").Append(response.Length).Append("\r\n");
        builder.Append("Connection: close\r\n\r\n");
        byte[] headerBytes = Encoding.ASCII.GetBytes(builder.ToString());
        stream.Write(headerBytes, 0, headerBytes.Length);
        stream.Write(response, 0, response.Length);
        stream.Flush();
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

    private static string ReadChunkedBody(NetworkStream stream)
    {
        StringBuilder body = new StringBuilder();
        while (true)
        {
            string sizeLine = ReadLine(stream);
            if (sizeLine == null) break;
            int semicolon = sizeLine.IndexOf(';');
            string hex = semicolon >= 0 ? sizeLine.Substring(0, semicolon) : sizeLine;
            int size = Convert.ToInt32(hex.Trim(), 16);
            if (size == 0)
            {
                string trailer;
                while ((trailer = ReadLine(stream)) != null && trailer.Length > 0) { }
                break;
            }
            byte[] chunk = new byte[size];
            int read = 0;
            while (read < size)
            {
                int count = stream.Read(chunk, read, size - read);
                if (count <= 0) break;
                read += count;
            }
            body.Append(Encoding.UTF8.GetString(chunk, 0, read));
            ReadLine(stream);
        }
        return body.ToString();
    }
}
