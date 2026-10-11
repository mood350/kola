import '../models/json.dart';
import '../models/wallet.dart';
import 'api_client.dart';

class WalletService {
  WalletService({ApiClient? client}) : _client = client ?? ApiClient();

  final ApiClient _client;

  Future<ApiResult<List<Wallet>>> list() {
    return _client.get(
      '/api/v1/wallets',
      decode: (json) => asList(json, Wallet.fromJson),
    );
  }

  /// Recharge du compte courant via GeniusPay : `POST /api/v1/payments/deposits`
  /// répond 202 et ne crédite rien. [checkoutUrl] est la page où le client
  /// choisit son opérateur et paie ; le compte est crédité quand GeniusPay
  /// confirme au backend, jamais par le retour de cette page.
  Future<ApiResult<({String reference, String? checkoutUrl})>> deposit(
    double amount, {
    required String idempotencyKey,
  }) {
    return _client.post(
      '/api/v1/payments/deposits',
      // APP : GeniusPay renverra vers la page pont du backend, qui rouvre
      // l'application par kola://app/depot.
      body: {'currency': 'XOF', 'amount': amount, 'channel': 'APP'},
      idempotencyKey: idempotencyKey,
      decode: (json) {
        final map = (json as Map).cast<String, dynamic>();
        return (
          reference: map['reference'] as String,
          checkoutUrl: map['checkoutUrl'] as String?,
        );
      },
    );
  }

  /// Versement du compte courant vers l'épargne Bankivi.
  Future<ApiResult<List<Wallet>>> depositToSavings(double amount) {
    return _client.post(
      '/api/v1/wallets/savings/deposit',
      body: {'currency': 'XOF', 'amount': amount},
      decode: (json) => asList(json, Wallet.fromJson),
    );
  }

  Future<ApiResult<List<Wallet>>> withdrawFromSavings(double amount) {
    return _client.post(
      '/api/v1/wallets/savings/withdraw',
      body: {'currency': 'XOF', 'amount': amount},
      decode: (json) => asList(json, Wallet.fromJson),
    );
  }
}
