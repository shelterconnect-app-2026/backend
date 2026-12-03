package org.shelterconnect.api.importing;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import org.springframework.stereotype.Component;

/** Only official animal photo hosts. No redirects, userinfo, custom ports or arbitrary source URLs. */
@Component
public class PublicImportPhotoClient {
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    static URI uri(String value) {
        URI uri;
        try {uri=URI.create(value);}catch(RuntimeException invalid){throw new IllegalArgumentException("IMPORT_PHOTO_URL_INVALID");}
        if(!java.util.Set.of("https","http").contains(uri.getScheme()) || uri.getHost()==null
            || !java.util.Set.of("openapi.animal.go.kr","www.animal.go.kr","animal.go.kr").contains(uri.getHost())
            || uri.getRawUserInfo()!=null || uri.getPort()!=-1 || uri.getRawFragment()!=null)
            throw new IllegalArgumentException("IMPORT_PHOTO_URL_INVALID");
        return URI.create("https"+uri.toString().substring(uri.getScheme().length()));
    }
    public byte[] fetch(String value) {
        var request=HttpRequest.newBuilder(uri(value)).timeout(Duration.ofSeconds(30)).GET().build();
        try {
            var response=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
            try(var stream=response.body()) {
                if(response.statusCode()!=200)throw new IllegalStateException("IMPORT_PHOTO_DOWNLOAD_FAILED");
                byte[] bytes=stream.readNBytes(5*1024*1024+1);
                if(bytes.length==0 || bytes.length>5*1024*1024)throw new IllegalStateException("IMPORT_PHOTO_SIZE_INVALID");
                return bytes;
            }
        } catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("IMPORT_PHOTO_DOWNLOAD_FAILED");}
        catch(java.io.IOException failure){throw new IllegalStateException("IMPORT_PHOTO_DOWNLOAD_FAILED");}
    }
}
