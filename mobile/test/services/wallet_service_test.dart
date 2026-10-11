import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:mobile/services/api_client.dart';
import 'package:mobile/services/storage_service.dart';
import 'package:mobile/services/wallet_service.dart';
import 'package:mocktail/mocktail.dart';

class MockStorageService extends Mock implements StorageService {}

void main() {
  test(
    'deposit() ouvre un dépôt GeniusPay avec la clé et lit le lien de paiement',
    () async {
      final storage = MockStorageService();
      when(() => storage.getToken()).thenAnswer((_) async => 'test-token');

      final mockHttp = MockClient((request) async {
        expect(request.url.path, '/api/v1/payments/deposits');
        expect(request.headers['Idempotency-Key'], 'cle-1');
        expect(jsonDecode(request.body), {
          'currency': 'XOF',
          'amount': 5000.0,
          'channel': 'APP',
        });
        return http.Response(
          jsonEncode({
            'success': true,
            'data': {
              'reference': 'TXN-1',
              'status': 'PENDING',
              'amount': 5000,
              'currency': 'XOF',
              'checkoutUrl': 'https://pay.genius.ci/x',
            },
          }),
          202,
        );
      });

      final service = WalletService(
        client: ApiClient(httpClient: mockHttp, storageService: storage),
      );
      final result = await service.deposit(5000, idempotencyKey: 'cle-1');

      expect(result.success, true);
      expect(result.data?.reference, 'TXN-1');
      expect(result.data?.checkoutUrl, 'https://pay.genius.ci/x');
    },
  );
}
