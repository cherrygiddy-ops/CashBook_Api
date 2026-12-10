
package com.cashbook.transactions;

import com.cashbook.auth.AuthService;
import com.cashbook.auth.users.User;
import com.cashbook.businessMember.BusinessAccessService;
import com.cashbook.cashbook.Cashbook;
import com.cashbook.cashbook.CashbookRepository;
import com.cashbook.cashbookMember.CashbookMemberRepository;
import com.cashbook.cashbookMember.CashbookMemberRole;
import com.cashbook.category.Category;
import com.cashbook.category.CategoryRepository;
import com.cashbook.contacts.Contact;
import com.cashbook.contacts.ContactRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.util.Comparator;
import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional
public class TransactionService {

    private final TransactionRepository transactionRepository;
    private final TransactionMapper transactionMapper;
    private final CashbookRepository cashbookRepository;
    private final CategoryRepository categoryRepository;
    private final ContactRepository contactRepository;
    private final AuthService authService;
    private final BusinessAccessService businessAccessService;
    private final CashbookMemberRepository cashbookMemberRepository;

    private final SecureRandom secureRandom = new SecureRandom();

    /**
     * Create a transaction.
     * Business OWNER, ACCOUNTANT and direct cashbook EDITOR are allowed.
     */
    public TransactionResponseDto create(TransactionRequestDto request) {

        Cashbook cashbook = getCashbook(request.getCashbookId());

        verifyCanEditCashbook(cashbook);

        Category category = getCategoryForBusiness(
                request.getCategoryId(),
                cashbook
        );

        Contact contact = getContactForBusiness(
                request.getContactId(),
                cashbook
        );

        User currentUser = authService.getCurrentUser();

        BigDecimal previousBalance = getCurrentBalance(cashbook);

        BigDecimal runningBalance = calculateBalance(
                previousBalance,
                request.getType(),
                request.getAmount()
        );

        Transaction transaction = new Transaction();

        transaction.setTransactionNumber(generateTransactionNumber());
        transaction.setTransactionDate(request.getTransactionDate());
        transaction.setType(request.getType());
        transaction.setAmount(request.getAmount());
        transaction.setRunningBalance(runningBalance);
        transaction.setRemarks(request.getRemarks());
        transaction.setPaymentMode(request.getPaymentMode());
        transaction.setCashbook(cashbook);
        transaction.setCategory(category);
        transaction.setContact(contact);
        transaction.setCreatedBy(currentUser);

        Transaction saved = transactionRepository.save(transaction);

        return transactionMapper.toResponse(saved);
    }

    /**
     * Get all transactions the current user is permitted to view.
     */
    @Transactional(readOnly = true)
    public List<TransactionResponseDto> getAll() {

        return transactionRepository.findAll()
                .stream()
                .filter(transaction ->
                        canViewCashbook(transaction.getCashbook())
                )
                .map(transactionMapper::toResponse)
                .toList();
    }

    /**
     * Get one transaction.
     */
    @Transactional(readOnly = true)
    public TransactionResponseDto getById(Long id) {

        Transaction transaction = getTransaction(id);

        verifyCanViewCashbook(transaction.getCashbook());

        return transactionMapper.toResponse(transaction);
    }

    /**
     * Get transactions belonging to a particular cashbook.
     */
    @Transactional(readOnly = true)
    public List<TransactionResponseDto> getByCashbook(Long cashbookId) {

        Cashbook cashbook = getCashbook(cashbookId);

        verifyCanViewCashbook(cashbook);

        return transactionRepository
                .findByCashbookIdOrderByTransactionDateDesc(cashbookId)
                .stream()
                .map(transactionMapper::toResponse)
                .toList();
    }

    /**
     * Update a transaction.
     * Business OWNER, ACCOUNTANT and direct cashbook EDITOR are allowed.
     */
    public TransactionResponseDto update(
            Long id,
            TransactionRequestDto request) {

        Transaction transaction = getTransaction(id);

        Cashbook oldCashbook = transaction.getCashbook();

        verifyCanEditCashbook(oldCashbook);

        Cashbook newCashbook = getCashbook(request.getCashbookId());

        verifyCanEditCashbook(newCashbook);

        Category category = getCategoryForBusiness(
                request.getCategoryId(),
                newCashbook
        );

        Contact contact = getContactForBusiness(
                request.getContactId(),
                newCashbook
        );

        // Preserve the original creator.
        transaction.setTransactionDate(request.getTransactionDate());
        transaction.setType(request.getType());
        transaction.setAmount(request.getAmount());
        transaction.setRemarks(request.getRemarks());
        transaction.setPaymentMode(request.getPaymentMode());
        transaction.setCashbook(newCashbook);
        transaction.setCategory(category);
        transaction.setContact(contact);

        Transaction updated = transactionRepository.save(transaction);

        // Recalculate the balances of the affected cashbooks.
        recalculateBalances(oldCashbook);

        if (!oldCashbook.getId().equals(newCashbook.getId())) {
            recalculateBalances(newCashbook);
        }

        return transactionMapper.toResponse(updated);
    }

    /**
     * Delete a transaction.
     * Only the business OWNER is allowed.
     */
    public void delete(Long id) {

        Transaction transaction = getTransaction(id);

        Cashbook cashbook = transaction.getCashbook();

        businessAccessService.verifyCanDeleteTransaction(
                getBusinessId(cashbook)
        );

        transactionRepository.delete(transaction);
        transactionRepository.flush();

        recalculateBalances(cashbook);
    }

    private Cashbook getCashbook(Long cashbookId) {
        return cashbookRepository.findById(cashbookId)
                .orElseThrow(() ->
                        new ResponseStatusException(
                                HttpStatus.NOT_FOUND,
                                "Cashbook not found"
                        )
                );
    }

    private Transaction getTransaction(Long id) {
        return transactionRepository.findById(id)
                .orElseThrow(() ->
                        new ResponseStatusException(
                                HttpStatus.NOT_FOUND,
                                "Transaction not found"
                        )
                );
    }

    /**
     * Get the business ID associated with a cashbook.
     */
    private Long getBusinessId(Cashbook cashbook) {

        if (cashbook.getBusiness() == null) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Cashbook is not associated with a business"
            );
        }

        return cashbook.getBusiness().getId();
    }

    /**
     * Check whether the current user can view a cashbook.
     */
    private boolean canViewCashbook(Cashbook cashbook) {
        try {
            verifyCanViewCashbook(cashbook);
            return true;
        } catch (ResponseStatusException exception) {
            if (exception.getStatusCode().value() == 403) {
                return false;
            }
            throw exception;
        }
    }

    /**
     * Check whether the user has a direct cashbook membership
     * with one of the specified roles.
     */
    private boolean hasDirectCashbookRole(
            Long cashbookId,
            CashbookMemberRole... allowedRoles
    ) {
        Long userId = businessAccessService.getCurrentUser().getId();

        return cashbookMemberRepository
                .findByCashbook_IdAndUser_Id(cashbookId, userId)
                .map(member ->
                        List.of(allowedRoles).contains(member.getMemberRole())
                )
                .orElse(false);
    }
    private void verifyCanViewCashbook(Cashbook cashbook) {

        boolean hasBusinessAccess =
                businessAccessService.canViewBusiness(
                        getBusinessId(cashbook)
                );

        boolean hasDirectAccess =
                hasDirectCashbookRole(
                        cashbook.getId(),
                        CashbookMemberRole.EDITOR,
                        CashbookMemberRole.MEMBER,
                        CashbookMemberRole.VIEWER
                );

        if (!hasBusinessAccess && !hasDirectAccess) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "You do not have permission to view this cashbook"
            );
        }
    }

    private void verifyCanEditCashbook(Cashbook cashbook) {

        boolean hasBusinessPermission =
                businessAccessService.canCreateTransactionInBusiness(
                        getBusinessId(cashbook)
                );

        boolean hasDirectPermission =
                hasDirectCashbookRole(
                        cashbook.getId(),
                        CashbookMemberRole.EDITOR
                );

        if (!hasBusinessPermission && !hasDirectPermission) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "You do not have permission to edit this cashbook"
            );
        }
    }


    private Category getCategoryForBusiness(
            Long categoryId,
            Cashbook cashbook) {

        if (categoryId == null) {
            return null;
        }

        Category category = categoryRepository.findById(categoryId)
                .orElseThrow(() ->
                        new ResponseStatusException(
                                HttpStatus.NOT_FOUND,
                                "Category not found"
                        )
                );

        if (category.getBusiness() == null
                || !category.getBusiness().getId()
                .equals(getBusinessId(cashbook))) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Category does not belong to this business"
            );
        }

        return category;
    }

    private Contact getContactForBusiness(
            Long contactId,
            Cashbook cashbook) {

        if (contactId == null) {
            return null;
        }

        Contact contact = contactRepository.findById(contactId)
                .orElseThrow(() ->
                        new ResponseStatusException(
                                HttpStatus.NOT_FOUND,
                                "Contact not found"
                        )
                );

        if (contact.getBusiness() == null
                || !contact.getBusiness().getId()
                .equals(getBusinessId(cashbook))) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Contact does not belong to this business"
            );
        }

        return contact;
    }

    private BigDecimal calculateBalance(
            BigDecimal previousBalance,
            TransactionType type,
            BigDecimal amount) {

        if (type == TransactionType.CASH_IN) {
            return previousBalance.add(amount);
        }

        if (type == TransactionType.CASH_OUT) {
            return previousBalance.subtract(amount);
        }

        throw new IllegalArgumentException(
                "Unsupported transaction type"
        );
    }

    private BigDecimal getCurrentBalance(Cashbook cashbook) {

        return transactionRepository
                .findTopByCashbookOrderByIdDesc(cashbook)
                .map(Transaction::getRunningBalance)
                .orElse(
                        cashbook.getOpeningBalance() != null
                                ? cashbook.getOpeningBalance()
                                : BigDecimal.ZERO
                );
    }

    /**
     * Recalculate balances chronologically after an update or deletion.
     */
    private void recalculateBalances(Cashbook cashbook) {

        BigDecimal balance = cashbook.getOpeningBalance() != null
                ? cashbook.getOpeningBalance()
                : BigDecimal.ZERO;

        List<Transaction> transactions =
                transactionRepository
                        .findByCashbookIdOrderByTransactionDateDesc(
                                cashbook.getId()
                        );

        transactions = transactions.stream()
                .sorted(
                        Comparator
                                .comparing(Transaction::getTransactionDate)
                                .thenComparing(Transaction::getId)
                )
                .toList();

        for (Transaction transaction : transactions) {

            balance = calculateBalance(
                    balance,
                    transaction.getType(),
                    transaction.getAmount()
            );

            transaction.setRunningBalance(balance);
        }

        transactionRepository.saveAll(transactions);
    }

    private String generateTransactionNumber() {

        String transactionNumber;

        do {
            transactionNumber = String.format(
                    "TXN-%06d",
                    secureRandom.nextInt(1_000_000)
            );

        } while (
                transactionRepository
                        .existsByTransactionNumber(transactionNumber)
        );

        return transactionNumber;
    }
}
