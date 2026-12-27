package android.bluetooth;
import java.io.IOException; import java.util.UUID;
public class BluetoothDevice {
 public String getName(){return "stub";} public String getAddress(){return "00:00";}
 public BluetoothSocket createRfcommSocketToServiceRecord(UUID u) throws IOException { throw new IOException("stub"); }
 public BluetoothSocket createInsecureRfcommSocketToServiceRecord(UUID u) throws IOException { throw new IOException("stub"); }
}
